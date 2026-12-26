package dev.spectralgi.material;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import javax.swing.*;
import javax.swing.border.EmptyBorder;

import static dev.spectralgi.material.LabPreview.*;
import static dev.spectralgi.material.LabStyle.*;

/** Small stand-alone client of the public pack compiler and CPU scattering code. */
@SuppressWarnings("serial")
public final class MaterialLab extends JPanel implements AutoCloseable {
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "SpectralGI material preview");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private final AtomicLong version = new AtomicLong();
    final LabView view = new LabView(this::pick);
    final LabControls controls = new LabControls(this::request, view::exposure);
    final PackEditor editor;
    final JButton split = button(tr("Compare", "左右对比"), this::toggle);
    final JButton export = button(tr("Export test", "导出试片"), this::save);
    final JButton studio = button(tr("Studio", "材质与布光"), () -> tab(false));
    final JButton script = button(tr("Program", "图形包"), () -> tab(true));
    final JComboBox<String> series = box(new String[]{tr("Key spectrum", "主灯光谱"),
            tr("Key BSDF × cos", "主灯 BSDF × cos"), tr("Total radiance", "出射光谱")});
    private final JPanel side = panel(new BorderLayout(0, 10));
    private final JPanel tabs = panel(new CardLayout());
    private final JLabel status = label("", GRAY), stages = label("", GRAY);
    private final Path output;
    private Program program;
    private boolean comparison, loading, busy;
    LabTake result;

    MaterialLab(Path examples, Path output) {
        super(new BorderLayout(1, 1));
        this.output = output;
        setBackground(LINE);
        status.putClientProperty("html.disable", Boolean.TRUE);
        stages.putClientProperty("html.disable", Boolean.TRUE);
        editor = new PackEditor(examples, output, this::apply, this::error, this::start);
        view.setTransferHandler(editor.drops());
        add(header(), BorderLayout.NORTH);
        add(view);
        add(options(), BorderLayout.EAST);
        add(footer(), BorderLayout.SOUTH);
        tab(false);
        showBusy(false);
    }

    private JPanel header() {
        var bar = panel(new BorderLayout(18, 0));
        bar.setBorder(new EmptyBorder(13, 18, 13, 18));
        var title = label(tr("SpectralGI    /    Material lab", "SpectralGI    /    材质试光台"), TEXT);
        title.setFont(FONT.deriveFont(Font.BOLD, 17f));
        bar.add(title, BorderLayout.WEST);
        var buttons = panel(new GridLayout(1, 2, 7, 0));
        buttons.add(split);
        buttons.add(export);
        var actions = panel(new BorderLayout(14, 0));
        series.setSelectedIndex(2);
        series.addActionListener(e -> view.channel(series.getSelectedIndex()));
        series.getAccessibleContext().setAccessibleName(tr("Curve", "光谱曲线"));
        actions.add(series);
        actions.add(buttons, BorderLayout.EAST);
        bar.add(actions, BorderLayout.EAST);
        return bar;
    }

    private JPanel options() {
        var right = side;
        right.setPreferredSize(new Dimension(337, 535));
        right.setBorder(new EmptyBorder(15, 17, 14, 17));
        var buttons = panel(new GridLayout(1, 2, 8, 0));
        buttons.add(studio);
        buttons.add(script);
        right.add(buttons, BorderLayout.NORTH);
        var holder = panel(new BorderLayout());
        holder.add(controls, BorderLayout.NORTH);
        var scroll = new JScrollPane(holder);
        scrollUI(scroll);
        scroll.getVerticalScrollBar().setUnitIncrement(18);
        tabs.add(scroll, "studio");
        tabs.add(editor, "script");
        right.add(tabs);
        var hint = label(tr("<html>Click the sample to measure a point. Drag the divider to compare.<br>" +
                "A &nbsp; Original &nbsp; / &nbsp; B &nbsp; Program applied</html>",
                "<html>点击试样取点，拖动分界线对照。<br>A　原材　　 B　应用图形包后</html>"), GRAY);
        hint.setFont(FONT.deriveFont(12f));
        right.add(hint, BorderLayout.SOUTH);
        return right;
    }

    private JPanel footer() {
        var footer = panel(new GridLayout(2, 1, 0, 4));
        footer.setBorder(new EmptyBorder(9, 19, 9, 19));
        footer.add(status);
        footer.add(stages);
        return footer;
    }

    @Override public void doLayout() {
        int width = editor.isVisible() ? Math.clamp(getWidth() * 46 / 100, 337, 650) : 337;
        if (side.getPreferredSize().width != width) side.setPreferredSize(new Dimension(width, 535));
        super.doLayout();
    }

    void tab(boolean draft) {
        ((CardLayout) tabs.getLayout()).show(tabs, draft ? "script" : "studio");
        revalidate();
        active(studio, !draft);
        active(script, draft);
    }

    private void toggle() {
        comparison = !comparison;
        active(split, comparison);
        view.compare(comparison);
    }

    private void showBusy(boolean on) {
        busy = on;
        export.setEnabled(!on && result != null);
    }

    void start(LabTake.Recipe recipe, List<Path> files) {
        loading = true;
        try {
            controls.setSetup(recipe.setup());
            controls.quality.setSelectedItem(recipe.quality());
            controls.exposure.setValue(recipe.ev());
            program = recipe.program();
            editor.install(program, files);
        } finally { loading = false; }
        renderAt(recipe.u(), recipe.v());
    }

    private void apply(Program next) {
        program = next;
        request();
    }

    private void request() {
        if (loading || program == null) return;
        if (result == null) renderAt(.5, .5);
        else {
            int size = result.edited().size();
            renderAt((result.point().x() + .5) / size, (result.point().y() + .5) / size);
        }
    }

    private void renderAt(double u, double v) {
        Setup s = controls.setup();
        Program p = program;
        Quality q = (Quality) controls.quality.getSelectedItem();
        LabTake previous = result;
        submit(() -> LabTake.expose(s, p, q, previous, u, v));
    }

    private void pick(int x, int y) {
        if (busy || result == null || !result.edited().valid(x, y)) return;
        var source = result;
        submit(() -> source.inspect(x, y));
    }

    private void submit(Callable<LabTake> operation) {
        showBusy(true);
        message(tr("Evaluating on CPU…", "正在用 CPU 计算…"), false);
        long ticket = version.incrementAndGet();
        cancel();
        worker.execute(() -> {
            if (version.get() != ticket) return;
            try {
                LabTake next = operation.call();
                SwingUtilities.invokeLater(() -> {
                    if (version.get() != ticket) return;
                    result = next;
                    view.showTake(next);
                    showBusy(false);
                    announce(next);
                });
            } catch (Exception | LinkageError | OutOfMemoryError failure) {
                SwingUtilities.invokeLater(() -> {
                    if (version.get() == ticket) {
                        showBusy(false);
                        error(failure.toString());
                    }
                });
            }
        });
    }

    private void announce(LabTake take) {
        var p = take.edited().program();
        var code = p.code();
        String unused = p.unused(take.edited().setup());
        String details = code.stages().stream().sorted().map(s -> s.id()).collect(java.util.stream.Collectors.joining(", "));
        message(tr("CPU   /   Direct lighting", "CPU   /   直接光") + "     ·     " + code.wordCount() +
                " words     ·     " + code.fingerprint().substring(0, 16), false);
        String text = unused.isEmpty() ? (details.isEmpty() ? tr("No program", "原材，无图形包") : details) :
                tr("Skipped here   ", "此环境未执行　") + unused;
        stages.setText(text);
        stages.setToolTipText(details);
        stages.setForeground(unused.isEmpty() ? GRAY : GOLD);
    }

    void error(String text) { message(text, true); }
    private void message(String text, boolean problem) {
        status.setForeground(problem ? WARN : MINT);
        status.setText(text);
        status.setToolTipText(text);
    }

    private void save() {
        if (result == null || busy) return;
        if (editor.pending() && JOptionPane.showConfirmDialog(this,
                tr("Export the displayed result without the pending edit?", "草稿尚未应用。导出当前显示的试片吗？"),
                "SpectralGI", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        try {
            Path folder = result.save(output, controls.exposure.getValue());
            message(tr("Saved    ", "已保存　") + folder, false);
        } catch (Exception e) { error(e.toString()); }
    }

    @Override public void close() {
        version.incrementAndGet();
        cancel();
        worker.shutdown();
    }

    private static void show(Path examples, Path output, Path input) {
        install();
        var window = new JFrame(tr("SpectralGI · Material lab", "SpectralGI · 材质试光台"));
        var client = new MaterialLab(examples, output);
        window.setContentPane(client);
        window.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        window.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent e) {
                if (!client.editor.discard()) return;
                client.close();
                window.dispose();
            }
        });
        window.setMinimumSize(new Dimension(850, 620));
        window.pack();
        var usable = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        window.setSize(Math.min(window.getWidth(), usable.width), Math.min(window.getHeight(), usable.height));
        window.setLocationRelativeTo(null);
        window.setVisible(true);
        try {
            Path folder = LabTake.Recipe.folder(input);
            if (folder != null) {
                client.start(LabTake.Recipe.read(folder), List.of(folder));
            } else client.start(new LabTake.Recipe(Setup.defaults(230), LabTake.load(List.of(input)),
                    Quality.DRAFT, 0, .5, .5), List.of(input));
        } catch (Exception e) {
            client.start(new LabTake.Recipe(Setup.defaults(230), Program.compile(LabTake.EMPTY), Quality.DRAFT, 0,
                    .5, .5), List.of());
            JOptionPane.showMessageDialog(window, e.toString(), "SpectralGI", JOptionPane.ERROR_MESSAGE);
        }
    }

    public static void main(String[] args) {
        if (args.length < 3 || args.length > 4)
            throw new IllegalArgumentException("Expected native library, examples, output and optional pack or take");
        System.load(Path.of(args[0]).toAbsolutePath().toString());
        Path examples = Path.of(args[1]), output = Path.of(args[2]);
        Path input = args.length == 4 ? Path.of(args[3]) : examples.resolve("temper.sgi");
        SwingUtilities.invokeLater(() -> show(examples, output, input));
    }
}
