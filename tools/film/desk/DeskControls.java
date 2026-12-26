package dev.spectralgi.desk;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.util.EnumMap;
import java.util.Map;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JSlider;
import javax.swing.SwingConstants;
import dev.spectralgi.desk.DeskStyle.Button;
import static dev.spectralgi.desk.DeskStyle.*;

/** One set of controls for the last displayed take. Only layer and file
 * changes need to lock the controls. A new EV can supersede a running look. */
final class DeskControls extends JPanel {
    private static final long serialVersionUID = 1L;
    private static final int WIDTH = 310;
    interface Listener {
        void grade(FilmTake.Settings desired, boolean defer);
        void attach(boolean camera);
        void reload();
    }

    final JSlider exposure = FilmGraph.exposure();
    final transient Map<FilmTake.Layer,Button> layers = new EnumMap<>(FilmTake.Layer.class);
    final Button reset, loadPost, clearPost, scene, refresh, look, perceptual, legacy, recorded;
    private final JLabel ev = readout(15), gain = readout(12), mean = readout(12), peak = readout(12);
    private final JLabel source = text(" ", SOFT, 12, false);
    private final JLabel stage = text(" ", SOFT, 12, false);
    private final JLabel negatives = text(" ", SOFT, 12, false);
    private final FilmGraph graph = new FilmGraph();
    private final JPanel layerRow = group();
    private final transient Listener listener;
    private transient FilmTake take;
    private transient FilmTake.Settings desired;
    private boolean updating;

    DeskControls(Listener listener) {
        this.listener = listener;
        setBackground(PANEL);
        setLayout(new BoxLayout(this,BoxLayout.Y_AXIS));
        setPreferredSize(new Dimension(WIDTH,570));
        setBorder(BorderFactory.createEmptyBorder(13,17,13,17));
        reset = new Button(tr("Reset","还原"), () -> request(take.original, false));
        refresh = new Button(tr("Reload","重读"), listener::reload);
        scene = new Button(tr("View file","场景"), () -> listener.attach(true));
        loadPost = new Button(tr("Open .sgi","载入 .sgi"), () -> listener.attach(false));
        clearPost = new Button(tr("Bypass","旁路"), () -> post(false));
        recorded = new Button(tr("Recorded","随片"), () -> post(true));
        perceptual = new Button("Oklab", () -> display(true));
        legacy = new Button(tr("Legacy","传统"), () -> display(false));
        look = new Button(tr("Light look","辉光效果"), this::toggleLook);
        scene.setToolTipText(tr("Load the original .sgscene camera and embedded post stage",
                "读取原始 .sgscene 的相机与内嵌后期程序"));
        refresh.setToolTipText(tr("Read inputs again, including the selected .sgi",
                "重新读取底片、参考图、场景及已选择的 .sgi"));
        recorded.setToolTipText(tr("Use the post stage stored with the film", "使用拍摄时的后期设置"));
        reset.setToolTipText(tr("Restore this take's initial layer and development", "恢复打开时的图层与显影设置"));
        for (var layer : FilmTake.Layer.values()) {
            var b = new Button(label(layer), () -> select(layer));
            if (!layer.file.isEmpty()) b.setToolTipText(layer.file);
            layers.put(layer, b);
        }
        exposure.addChangeListener(e -> {
            if (!updating && desired != null) {
                var s = desired;
                request(new FilmTake.Settings(s.layer(), exposure.getValue(), s.look(), s.perceptual(),
                        s.useRecorded(), s.post()), true);
            }
        });
        row(pair(text(tr("Film layer", "底片图层"), TEXT, 14, true), group(scene,refresh)),30,7);
        row(layerRow, 30, 6);
        row(source, 18, 12);
        rule();
        row(pair(text(tr("Exposure","曝光补偿"),TEXT,14,true),ev),21,3);
        row(exposure, 27, 0);
        row(pair(text("−8 EV",SOFT,11,false), text("+8 EV",SOFT,11,false)),15,1);
        row(pair(text(tr("Linear gain","线性增益"), SOFT, 12, false),gain),18,10);
        row(group(perceptual,legacy,look),30,13);
        rule();
        row(text(tr("Post program", "后期程序"), TEXT, 14, true),20,8);
        row(group(recorded,clearPost,loadPost),30,6);
        row(stage,18,12);
        rule();
        row(pair(text(tr("Luminance","线性亮度"),TEXT,14,true),text("log2(Y)",SOFT,12,false)),20,8);
        row(graph,78,3);
        row(pair(text(tr("Mean Y","平均 Y"), SOFT, 12, false),mean),17,1);
        row(pair(text(tr("Peak Y","峰值 Y"), SOFT, 12, false),peak),17,3);
        row(negatives,18,8);
        add(Box.createVerticalGlue());
        row(reset,32,0);
        lock(true, true);
    }

    private static JPanel group(Component... parts) {
        JPanel p = new JPanel(new GridLayout(1,0,5,0));
        p.setOpaque(false);
        for (var c : parts) p.add(c);
        return p;
    }
    private static JPanel pair(JComponent first, JComponent last) {
        var row = new JPanel(new BorderLayout(6,0));
        row.setOpaque(false);
        row.add(first,BorderLayout.CENTER);
        row.add(last,BorderLayout.EAST);
        return row;
    }
    private static JLabel readout(int size) {
        var label = text("—",ACCENT,size,false);
        label.setFont(MONO.deriveFont((float)size));
        label.setHorizontalAlignment(SwingConstants.RIGHT);
        return label;
    }
    private void row(JComponent c, int h, int after) {
        c.setAlignmentX(LEFT_ALIGNMENT);
        c.setMaximumSize(new Dimension(Integer.MAX_VALUE,h));
        c.setMinimumSize(new Dimension(1,h));
        c.setPreferredSize(new Dimension(WIDTH-34,h));
        add(c);
        if (after != 0) add(new Box.Filler(new Dimension(0,0),
                new Dimension(0,after),new Dimension(0,after)));
    }
    private void rule() {
        var line = new JPanel();
        line.setBackground(EDGE);
        row(line,1,12);
    }

    void lock(boolean busy, boolean strict) {
        boolean ready = take != null;
        for (var b : layers.values()) b.setEnabled(ready && !busy);
        for (var b : new Button[]{scene,refresh,loadPost}) b.setEnabled(ready && !busy);
        for (var c : new JComponent[]{reset,exposure,look,perceptual,legacy,clearPost,recorded})
            c.setEnabled(ready && !strict);
    }
    void show(FilmTake.Proof frame) {
        var next = frame.plane().take();
        if (take != next) {
            take = next;
            layerRow.removeAll();
            for (var key : take.layers()) layerRow.add(layers.get(key));
            layerRow.revalidate();
            layerRow.repaint();
        }
        reflect(frame.settings());
        var stats = frame.plane().stats();
        graph.show(stats);
        mean.setText(fmt("%.6g",stats.mean()));
        peak.setText(fmt("%.6g",stats.peak()));
        negatives.setText(fmt(tr("Pixels with negative RGB    %,d", "含负通道的像素    %,d"),stats.negative()));
        negatives.setToolTipText(tr("Signed film channels are included without clipping.",
                "统计和取样保留线性底片中的负通道。"));
    }
    private void reflect(FilmTake.Settings s) {
        desired = s;
        updating = true;
        try {
            exposure.setValue(s.steps());
            ev.setText(fmt("%+.2f EV",s.ev()));
            try { gain.setText(fmt("%.6g",take.exposure(s.steps()))); }
            catch (IllegalArgumentException ex) { gain.setText("—"); }
            layers.forEach((key,b) -> b.active(key == s.layer()));
            look.active(s.look());
            perceptual.active(s.perceptual());
            legacy.active(!s.perceptual());
            recorded.active(s.useRecorded() && s.post() == null);
            clearPost.active(!s.useRecorded() && s.post() == null);
            loadPost.active(s.post() != null);
            var view = take.view;
            var file = take.path(s.layer());
            source.setText(file.getFileName() + "   /   " + (view == null ? tr("No view","未载入场景") : view.getFileName()));
            source.setToolTipText(file + (view == null ? "" : "   /   " + view));
            String id = take.postId(s);
            Color status = SOFT;
            String label;
            if (s.post() != null) label = s.post().path().getFileName().toString();
            else if (!s.useRecorded()) label = tr("Custom post disabled","已跳过自定义后期");
            else if (take.missingPost()) {
                label = tr("Load original view or pack","缺少原始程序，请载入场景或图形包");
                status = AMBER;
            } else if (take.recovered()) label = tr("Matched by pixel comparison","已逐像素核对旧版后期包");
            else if (take.hasPost()) label = tr("Post  /  ","已还原  /  ") + id.substring(0,14);
            else label = tr("No custom post","无自定义后期");
            stage.setText(label);
            stage.setToolTipText(id);
            stage.setForeground(status);
        } finally { updating = false; }
    }

    private void request(FilmTake.Settings s, boolean defer) {
        if (s.equals(desired)) return;
        reflect(s);
        listener.grade(s, defer);
    }
    private void select(FilmTake.Layer value) {
        var s = desired;
        request(new FilmTake.Settings(value,s.steps(),s.look(),s.perceptual(),s.useRecorded(),s.post()),false);
    }
    private void post(boolean enabled) {
        var s = desired;
        request(new FilmTake.Settings(s.layer(),s.steps(),s.look(),s.perceptual(),enabled,null),false);
    }
    private void display(boolean mapped) {
        var s = desired;
        request(new FilmTake.Settings(s.layer(),s.steps(),s.look(),mapped,s.useRecorded(),s.post()),false);
    }
    private void toggleLook() {
        var s = desired;
        request(new FilmTake.Settings(s.layer(),s.steps(),!s.look(),s.perceptual(),s.useRecorded(),s.post()),false);
    }
}
