package dev.spectralgi.desk;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GraphicsEnvironment;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import javax.swing.*;
import javax.swing.filechooser.FileNameExtensionFilter;
import dev.spectralgi.desk.DeskStyle.Button;
import static dev.spectralgi.desk.DeskStyle.*;

/** A local, CPU-only display lab for a SpectralGI film. */
public final class FilmDesk extends JPanel implements DeskSession.View, DeskControls.Listener, AutoCloseable {
    private static final long serialVersionUID = 1L;
    private final transient List<Path> libraries;
    private final transient Path copies;
    private transient Path recent;
    final transient DeskSession session = new DeskSession(this);
    final FilmCanvas canvas = new FilmCanvas(this::inspect,this::syncView);
    final DeskControls controls = new DeskControls(this);
    final JLabel status = text(" ",SOFT,12,false);
    private final JLabel title = text(tr("No open film","尚未打开底片"), TEXT,14,true);
    private final JLabel resolution = text("—",SOFT,12,false);
    private final JLabel match = text(" ",ACCENT,12,false);
    private final JLabel zoom = text(" ",SOFT,12,false);
    private final JLabel pixel = text(" ",TEXT,12,false);
    private final JLabel rgb = text(" ",TEXT,12,false);
    private final Button open = new Button(tr("Open film","打开底片"),this::choose);
    private final Button gallery = new Button(tr("Library","片库"),this::library);
    final Button save = new Button(tr("Save copy","另存 PNG"),this::saveCopy).primary();
    final Button fit = new Button(tr("Fit","适合"),canvas::fit);
    final Button actual = new Button("100%",() -> canvas.magnify(1));
    final Button large = new Button("200%",() -> canvas.magnify(2));
    final Button limits = new Button(tr("Limits","端点"),canvas::toggleLimits);
    final Button custom = new Button(tr("Developed","显影"),() -> canvas.setMode(FilmCanvas.Mode.PROOF));
    final Button split = new Button(tr("Compare","分屏"),() -> canvas.setMode(FilmCanvas.Mode.SPLIT));
    final Button reference = new Button(tr("Saved","原片"),() -> canvas.setMode(FilmCanvas.Mode.REFERENCE));
    final Button radius = new Button("1 × 1",this::nextRadius);
    private int sampleSize;

    FilmDesk(List<Path> libraries, Path copies) {
        super(new BorderLayout());
        this.libraries = List.copyOf(libraries);
        this.copies = copies;
        setBackground(VOID);
        setPreferredSize(new Dimension(1360,800));
        var header = strip(INK,12,18);
        var identity = new JPanel(new BorderLayout(14,0));
        identity.setOpaque(false);
        identity.add(text("SpectralGI",ACCENT,18,true),BorderLayout.WEST);
        identity.add(text(tr("Film Desk", "光谱暗房"),TEXT,15,true),BorderLayout.CENTER);
        var actions = flow(open,gallery,save);
        header.add(identity,BorderLayout.WEST);
        header.add(actions,BorderLayout.EAST);
        header.add(title,BorderLayout.CENTER);
        add(header,BorderLayout.NORTH);
        add(controls,BorderLayout.EAST);

        var stage = new JPanel(new BorderLayout());
        stage.setOpaque(false);
        var tools = strip(new Color(0x151d23),8,14);
        tools.add(flow(fit,actual,large,zoom),BorderLayout.WEST);
        tools.add(flow(limits,custom,split,reference),BorderLayout.EAST);
        stage.add(tools,BorderLayout.NORTH);
        stage.add(canvas,BorderLayout.CENTER);
        var probe = strip(INK,9,14);
        rgb.setFont(MONO.deriveFont(14f));
        pixel.setFont(MONO);
        fixedSize(radius,74,26);
        radius.setToolTipText(tr("Sample size on the current linear EXR", "取样范围，使用所选线性 EXR 图层"));
        probe.add(flow(radius,pixel),BorderLayout.WEST);
        probe.add(rgb,BorderLayout.CENTER);
        probe.add(resolution,BorderLayout.EAST);
        stage.add(probe,BorderLayout.SOUTH);
        add(stage,BorderLayout.CENTER);

        var footer = strip(FIELD,8,18);
        footer.add(status,BorderLayout.CENTER);
        footer.add(match,BorderLayout.EAST);
        add(footer,BorderLayout.SOUTH);
        setTransferHandler(new FileDrop());
        bind("control O", this::choose);
        bind("control S", () -> { if (save.isEnabled()) saveCopy(); });
        bind("control R", this::reload);
        bind("0",canvas::fit);
        bind("1",() -> canvas.magnify(1));
        bind("2",() -> canvas.magnify(2));
        bind("H",() -> { if (limits.isEnabled()) canvas.toggleLimits(); });
        bind("C",() -> canvas.setMode(canvas.mode() == FilmCanvas.Mode.SPLIT
                ? FilmCanvas.Mode.PROOF : FilmCanvas.Mode.SPLIT));
        bind("R",() -> { if (controls.reset.isEnabled()) controls.reset.doClick(0); });
        bind("ESCAPE", () -> canvas.setMode(FilmCanvas.Mode.PROOF));
        limits.setToolTipText(tr("H • Highlight output RGB endpoints. The saved copy excludes these marks.",
                "H 显示显影结果的通道端点。标记不会写入 PNG。"));
        split.setToolTipText(tr("Drag the divider or Shift-click to move it", "拖动分隔线，或按住 Shift 点击定位"));
        save.setToolTipText(tr("Save the developed pixels at full resolution", "另存全分辨率的显影结果"));
        pending(DeskSession.State.IDLE);
        message(tr("Open a take, or drop a render folder here", "打开底片，或将渲染目录拖入这里"), SOFT);
    }

    private static JPanel strip(Color color, int y, int x) {
        var p = new JPanel(new BorderLayout(20,0));
        p.setBackground(color);
        p.setBorder(BorderFactory.createEmptyBorder(y,x,y,x));
        return p;
    }
    private static JPanel flow(JComponent... parts) {
        var group = new JPanel(new FlowLayout(FlowLayout.LEADING,5,0));
        group.setOpaque(false);
        for (var part : parts) group.add(part);
        return group;
    }
    private void bind(String stroke, Runnable r) {
        registerKeyboardAction(e -> r.run(),KeyStroke.getKeyStroke(stroke),WHEN_IN_FOCUSED_WINDOW);
    }

    private void message(String value, Color color) {
        status.setText(value);
        status.setToolTipText(value);
        status.setForeground(color);
    }
    private void nextRadius() {
        sampleSize = switch (sampleSize) { case 0 -> 1; case 1 -> 4; case 4 -> 16; default -> 0; };
        int side = sampleSize * 2 + 1;
        radius.setText(side + " × " + side);
        canvas.radius(sampleSize);
    }
    private void inspect(FrameStats.Sample s) {
        pixel.setText(fmt("x %d   y %d",s.x(),s.y()));
        rgb.setText(fmt("R %.5g    G %.5g    B %.5g",s.red(),s.green(),s.blue()));
        rgb.setToolTipText(fmt(tr("Mean of %d film pixels, origin at upper left", "从左上角计，实际平均 %d 个底片像素"),s.count()));
    }

    private void syncView() {
        if (session.current() == null) return;
        var m = canvas.mode();
        limits.active(canvas.limits());
        limits.setEnabled(m != FilmCanvas.Mode.REFERENCE);
        custom.active(m == FilmCanvas.Mode.PROOF);
        split.active(m == FilmCanvas.Mode.SPLIT);
        reference.active(m == FilmCanvas.Mode.REFERENCE);
        fit.active(canvas.fitted());
        actual.active(!canvas.fitted() && Math.abs(canvas.nativeScale()-1) < 1e-6);
        large.active(!canvas.fitted() && Math.abs(canvas.nativeScale()-2) < 1e-6);
        zoom.setText(fmt(" %.1f%%",canvas.nativeScale()*100));
    }

    @Override public void pending(DeskSession.State state) {
        boolean idle = state == DeskSession.State.IDLE;
        boolean loaded = session.current() != null;
        boolean available = loaded && session.current().match() != null;
        limits.setEnabled(loaded && canvas.mode() != FilmCanvas.Mode.REFERENCE);
        open.setEnabled(state != DeskSession.State.SAVING);
        gallery.setEnabled(open.isEnabled() && !libraries.isEmpty());
        save.setEnabled(loaded && idle);
        for (var b : new Button[]{custom,fit,actual,large,radius}) b.setEnabled(loaded);
        for (var b : new Button[]{split,reference}) b.setEnabled(available);
        controls.lock(!idle,!idle && state != DeskSession.State.GRADING);
        if (!idle) {
            String note = switch (state) {
                case LOADING -> tr("Reading local film files…","正在读取本地底片…");
                case SAVING -> tr("Saving a full-size PNG copy…","正在写入全分辨率 PNG 副本…");
                default -> tr("Developing on CPU…","正在用 CPU 显影…");
            };
            message(note,AMBER);
            match.setText(" ");
        }
    }

    @Override public void ready(FilmTake.Proof frame, boolean reset) {
        var take = frame.plane().take();
        recent = take.input.getParent();
        title.setText(take.title());
        title.setToolTipText(take.input.toString());
        resolution.setText(fmt("%d × %d",frame.display().getWidth(),frame.display().getHeight()));
        controls.show(frame);
        canvas.show(frame,reset);
        pending(DeskSession.State.IDLE);
        var m = frame.match();
        match.setForeground(m == null ? SOFT : m.changed() == 0 ? ACCENT : TEXT);
        match.setText(m == null ? tr("No reference PNG","未附原片 PNG")
                : m.changed() == 0 ? fmt(tr("Saved PNG matches all %,d pixels","与原片 %,d 像素全部吻合"),m.pixels())
                : fmt(tr("%,d different pixels    MAE %.3f / 255","差异 %,d 像素    平均绝对误差 %.3f / 255"),m.changed(),m.mae()));
        match.setToolTipText(m == null ? null : fmt(tr("Maximum channel difference %d / 255",
                "通道最大绝对差 %d / 255"),m.maximum()));
        if (take.externalDisplay()) message(tr("This film used an external PNG shader. It will not run here.",
                "原片使用外部着色器，当前显影不执行该程序"),AMBER);
        else if (take.missingPost() && frame.settings().useRecorded() && frame.settings().post() == null)
            message(tr("Original post stage unavailable. Load a view or matching pack.",
                    "未还原拍摄时的后期。请载入原始场景或匹配的图形包。"), AMBER);
        else message(tr("Wheel to zoom    ·    Drag to pan    ·    C to compare    ·    R to reset",
                "滚轮缩放    ·    拖动平移    ·    C 分屏    ·    R 还原    ·    Ctrl+S 另存"),SOFT);
    }

    @Override public void failure(Throwable error) {
        if (session.current() != null) ready(session.current(),false);
        else pending(DeskSession.State.IDLE);
        String note = error instanceof FileAlreadyExistsException
                ? tr("File exists. Choose a new name.","文件已存在，请换一个新文件名。")
                : error instanceof OutOfMemoryError
                ? tr("Film exceeds the desk memory budget.","底片超过可用内存。")
                : error.getMessage() == null ? error.toString() : error.getMessage();
        message(tr("Could not apply   /   ","未应用更改   /   ") + note,DeskStyle.ERROR);
    }

    @Override public void finished(Path file) {
        ready(session.current(),false);
        message(tr("Saved   /   ","副本已保存   /   ") + file,ACCENT);
    }
    @Override public void grade(FilmTake.Settings s, boolean defer) { session.grade(s,defer); }
    @Override public void reload() { session.reload(); }
    @Override public void close() { session.close(); }

    private JFileChooser chooser(String caption, Path initial) {
        var fc = new JFileChooser();
        fc.setDialogTitle(caption);
        if (initial != null && Files.isDirectory(initial)) fc.setCurrentDirectory(initial.toFile());
        return fc;
    }

    private void choose() {
        if (!open.isEnabled()) return;
        var fc = chooser(tr("Open film","打开底片"),recent);
        fc.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
        fc.setFileFilter(new FileNameExtensionFilter("SpectralGI  /  render.txt, final.png, EXR","exr","txt","png"));
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) session.open(fc.getSelectedFile().toPath());
    }
    @Override public void attach(boolean camera) {
        if (!session.idle() || session.current() == null) return;
        var fc = chooser(camera ? tr("View","原始场景") : tr("Post stage","后期程序"),recent);
        fc.setFileFilter(new FileNameExtensionFilter(camera ? "SpectralGI scene" : "SpectralGI graphics",
                camera ? "sgscene" : "sgi"));
        if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION)
            session.attach(fc.getSelectedFile().toPath(),camera);
    }
    private void saveCopy() {
        if (!session.idle() || session.current() == null) return;
        String name = session.current().plane().take().title().replaceFirst("(?i)\\.exr$", "");
        Path target = copies == null ? recent : copies;
        try {
            Files.createDirectories(target);
            var fc = chooser(tr("Save a PNG copy","另存 PNG 副本"),target);
            fc.setAcceptAllFileFilterUsed(false);
            fc.setFileFilter(new FileNameExtensionFilter("PNG","png"));
            fc.setSelectedFile(target.resolve(name+"-proof.png").toFile());
            if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
            Path file = fc.getSelectedFile().toPath();
            if (!file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".png"))
                file = file.resolveSibling(file.getFileName()+".png");
            session.save(file);
        } catch (java.io.IOException ex) { failure(ex); }
    }

    static List<Path> completed(Path directory) throws java.io.IOException {
        if (!Files.isDirectory(directory)) return List.of();
        try (var children = Files.list(directory)) {
            return children.filter(Files::isDirectory)
                    .filter(p -> Files.isRegularFile(p.resolve("render.txt"))
                            && Files.isRegularFile(p.resolve("final.png")) && Files.isRegularFile(p.resolve("beauty.exr")))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        }
    }

    private void library() {
        var menu = new JPopupMenu();
        for (Path root : libraries) {
            List<Path> takes;
            try { takes = completed(root); }
            catch (java.io.IOException ex) { failure(ex); return; }
            if (takes.isEmpty()) continue;
            if (menu.getComponentCount() > 0) menu.addSeparator();
            var group = new JMenuItem(root.toString());
            group.putClientProperty("html.disable", true);
            group.setEnabled(false);
            menu.add(group);
            for (Path dir : takes) {
                var item = new JMenuItem();
                item.putClientProperty("html.disable",true);
                item.setText(dir.getFileName().toString());
                item.setFont(FONT);
                item.addActionListener(e -> session.open(dir));
                menu.add(item);
            }
        }
        if (menu.getComponentCount() > 0) menu.show(gallery,0,gallery.getHeight());
        else message(tr("No finished films in the local library yet","片库暂时没有带 EXR 的完整底片"),AMBER);
    }

    private boolean drop(Path input) {
        String name = input.getFileName() == null ? "" : input.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".sgscene") || name.endsWith(".sgi")) {
            if (session.current() == null || !session.idle()) {
                message(tr("Open a film first","请先打开底片，等待显影完成"),AMBER);
                return false;
            }
            session.attach(input,name.endsWith(".sgscene"));
        } else session.open(input);
        return true;
    }

    private final class FileDrop extends TransferHandler {
        private static final long serialVersionUID = 1L;
        @Override public boolean canImport(TransferSupport s) {
            return open.isEnabled() && s.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.javaFileListFlavor);
        }
        @Override public boolean importData(TransferSupport s) {
            if (!canImport(s)) return false;
            try {
                var files = (List<?>)s.getTransferable().getTransferData(java.awt.datatransfer.DataFlavor.javaFileListFlavor);
                if (files.size() != 1 || !(files.getFirst() instanceof java.io.File file)) {
                    message(tr("Drop a single file or directory","每次请拖入一个文件或目录"),AMBER);
                    return false;
                }
                return drop(file.toPath());
            } catch (java.io.IOException | java.awt.datatransfer.UnsupportedFlavorException ex) {
                message(ex.toString(),DeskStyle.ERROR);
                return false;
            }
        }
    }

    public static void main(String[] args) {
        List<Path> roots = new ArrayList<>();
        Path initial = null, output = null;
        for (int i = 0; i < args.length; ++i) switch (args[i]) {
            case "--library" -> roots.add(Path.of(args[++i]).toAbsolutePath().normalize());
            case "--copies" -> output = Path.of(args[++i]).toAbsolutePath().normalize();
            default -> {
                if (initial != null || args[i].startsWith("--"))
                    throw new IllegalArgumentException("FilmDesk [--library DIR]... [--copies DIR] [TAKE]");
                initial = Path.of(args[i]);
            }
        }
        if (GraphicsEnvironment.isHeadless()) throw new IllegalStateException("Film Desk needs a graphical desktop.");
        Path first = initial, copies = output;
        SwingUtilities.invokeLater(() -> {
            var desk = new FilmDesk(roots,copies);
            var frame = new JFrame(tr("SpectralGI   /   Film Desk","SpectralGI   /   光谱暗房"));
            frame.setContentPane(desk);
            frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            frame.addWindowListener(new WindowAdapter() {
                @Override public void windowClosing(WindowEvent event) {
                    if (desk.session.state() == DeskSession.State.SAVING) return;
                    desk.close();
                    frame.dispose();
                }
            });
            frame.pack();
            var bounds = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            frame.setMinimumSize(new Dimension(Math.min(bounds.width,980),Math.min(bounds.height,708)));
            frame.setSize(Math.min(bounds.width,frame.getWidth()), Math.min(bounds.height,frame.getHeight()));
            frame.setLocationRelativeTo(null);
            frame.setVisible(true);
            if (first != null) desk.session.open(first);
        });
    }
}
