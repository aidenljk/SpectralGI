package dev.spectralgi.desk;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.awt.image.BufferedImage;
import java.util.function.Consumer;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import static dev.spectralgi.desk.DeskStyle.*;

final class FilmCanvas extends JPanel {
    private static final long serialVersionUID = 1L;
    private static final int PAD = 16;
    enum Mode { PROOF, SPLIT, REFERENCE }

    private final transient Consumer<FrameStats.Sample> probe;
    private final transient Runnable notifyView;
    private transient FilmTake.Proof proof;
    private Mode mode = Mode.PROOF;
    private double zoom, slide = .50, panX, panY;
    private Point drag;
    private boolean movingSplit, limits;
    private int radius, sampleX = -1, sampleY = -1;

    FilmCanvas(Consumer<FrameStats.Sample> probe, Runnable notifyView) {
        this.probe = probe;
        this.notifyView = notifyView;
        setBackground(VOID);
        setMinimumSize(new Dimension(250, 180));
        var mouse = new MouseAdapter() {
            @Override public void mouseWheelMoved(MouseWheelEvent e) {
                if (proof == null) return;
                double next = scale() * Math.pow(1.25, -e.getPreciseWheelRotation());
                zoom(next, e.getX(), e.getY());
                point(e.getPoint());
            }
            @Override public void mouseMoved(MouseEvent e) {
                if (proof == null) return;
                point(e.getPoint());
                cursor(onSlider(e.getX()) ? Cursor.E_RESIZE_CURSOR : Cursor.CROSSHAIR_CURSOR);
            }
            @Override public void mouseExited(MouseEvent e) {
                if (drag == null) cursor(Cursor.DEFAULT_CURSOR);
            }
            @Override public void mousePressed(MouseEvent e) {
                if (proof == null || !SwingUtilities.isLeftMouseButton(e)) return;
                movingSplit = onSlider(e.getX()) || e.isShiftDown() && mode == Mode.SPLIT;
                if (movingSplit) split(e.getX());
                else if (e.getClickCount() == 2) {
                    if (zoom == 0) zoom(1/deviceScale(), e.getX(), e.getY());
                    else fit();
                } else point(e.getPoint());
                drag = e.getPoint();
            }
            @Override public void mouseReleased(MouseEvent e) {
                drag = null;
                movingSplit = false;
                if (proof != null) point(e.getPoint());
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (drag == null || proof == null) return;
                if (movingSplit) split(e.getX());
                else {
                    panX += e.getX() - drag.x;
                    panY += e.getY() - drag.y;
                    clampPan();
                    cursor(Cursor.MOVE_CURSOR);
                    repaint();
                }
                drag = e.getPoint();
                point(drag);
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
        addMouseWheelListener(mouse);
        addComponentListener(new java.awt.event.ComponentAdapter() {
            @Override public void componentResized(java.awt.event.ComponentEvent e) {
                if (proof != null) {
                    clampPan();
                    notifyView.run();
                }
            }
        });
    }

    void show(FilmTake.Proof value, boolean reset) {
        proof = value;
        if (reset || sampleX >= value.display().getWidth() || sampleY >= value.display().getHeight()) {
            limits = false;
            slide = .5;
            zoom = panX = panY = 0;
            mode = Mode.PROOF;
            sampleX = value.display().getWidth()/2;
            sampleY = value.display().getHeight()/2;
        } else if (value.match() == null) mode = Mode.PROOF;
        refreshProbe();
        notifyView.run();
        repaint();
    }

    void setMode(Mode value) {
        mode = proof != null && proof.match() != null ? value : Mode.PROOF;
        notifyView.run();
        repaint();
    }
    boolean limits() { return limits && mode != Mode.REFERENCE; }
    void toggleLimits() { limits = !limits; notifyView.run(); repaint(); }
    Mode mode() { return mode; }
    boolean fitted() { return zoom == 0; }
    void fit() { zoom = panX = panY = 0; notifyView.run(); repaint(); }
    private double deviceScale() {
        var gc = getGraphicsConfiguration();
        return gc == null ? 1 : gc.getDefaultTransform().getScaleX();
    }
    double nativeScale() { return scale()*deviceScale(); }
    void magnify(double value) { zoom(value/deviceScale(), getWidth()/2, getHeight()/2); }
    double scale() {
        if (zoom != 0 || proof == null) return zoom;
        return Math.min((double)Math.max(1, getWidth()-2*PAD) / proof.display().getWidth(),
                (double)Math.max(1, getHeight()-2*PAD) / proof.display().getHeight());
    }
    void radius(int r) {
        radius = r;
        refreshProbe();
    }

    private void cursor(int code) { setCursor(Cursor.getPredefinedCursor(code)); }
    private int divider() { return (int)Math.round(getWidth() * slide); }
    private boolean onSlider(int x) { return mode == Mode.SPLIT && Math.abs(x-divider()) <= 12; }
    private void split(int x) {
        slide = Math.clamp((double)x/Math.max(1, getWidth()), .025, .975);
        repaint();
    }
    private void zoom(double target, int x, int y) {
        if (proof == null) return;
        double prior = scale();
        zoom = Math.clamp(target, Math.min(prior,.02), 24);
        panX = (x - getWidth() * .5) * (1 - zoom/prior) + panX * zoom/prior;
        panY = (y - getHeight() * .5) * (1 - zoom/prior) + panY * zoom/prior;
        clampPan();
        notifyView.run();
        repaint();
    }
    private void clampPan() {
        double dx = Math.max(0, (proof.display().getWidth()*scale() - getWidth())*.5 + PAD);
        double dy = Math.max(0, (proof.display().getHeight()*scale() - getHeight())*.5 + PAD);
        panX = Math.clamp(panX, -dx, dx);
        panY = Math.clamp(panY, -dy, dy);
    }

    Rectangle boundsOnScreen() {
        int w = Math.max(1, (int)Math.round(proof.display().getWidth()*scale()));
        int h = Math.max(1, (int)Math.round(proof.display().getHeight()*scale()));
        return new Rectangle((int)Math.round((getWidth()-w)*.5+panX),
                (int)Math.round((getHeight()-h)*.5+panY), w, h);
    }

    private void point(Point p) {
        Rectangle bounds = boundsOnScreen();
        if (!bounds.contains(p)) return;
        int x = (int)((p.x-bounds.x+.5)*proof.display().getWidth()/bounds.width);
        int y = (int)((p.y-bounds.y+.5)*proof.display().getHeight()/bounds.height);
        if (x == sampleX && y == sampleY) return;
        sampleX = x;
        sampleY = y;
        refreshProbe();
    }

    private void refreshProbe() {
        if (proof != null && sampleX >= 0)
            probe.accept(FrameStats.sample(proof.plane().image(), sampleX, sampleY, radius));
    }

    private void draw(Graphics2D g, BufferedImage image, Rectangle r) {
        g.drawImage(image, r.x, r.y, r.width, r.height, null);
    }
    private void hint(Graphics2D g, String value, int x, int y, boolean alignRight) {
        g.setFont(FONT.deriveFont(12f));
        int w = g.getFontMetrics().stringWidth(value)+20;
        if (alignRight) x -= w;
        g.setColor(new Color(0xC112181D, true));
        g.fillRoundRect(x,y,w,26,9,9);
        g.setColor(TEXT);
        g.drawString(value, x+10, y+17);
    }

    @Override protected void paintComponent(Graphics raw) {
        super.paintComponent(raw);
        var g = (Graphics2D)raw.create();
        smooth(g);
        try {
            if (proof == null) {
                int cx=getWidth()/2, cy=getHeight()/2;
                g.setColor(EDGE);
                for (int i=-3; i<=3; ++i) {
                    g.drawRoundRect(cx-53+i*4,cy-79-i*2,106,58,8,8);
                }
                g.setFont(FONT.deriveFont(16f));
                g.setColor(TEXT);
                String line = tr("Drop a render folder or an RGB EXR", "拖入渲染目录或 RGB EXR");
                g.drawString(line, cx-g.getFontMetrics().stringWidth(line)/2, cy+21);
                g.setFont(FONT);
                g.setColor(SOFT);
                String hint = tr("Local development with the SpectralGI CPU look", "用 SpectralGI 的 CPU 后期在本机显影");
                g.drawString(hint, cx-g.getFontMetrics().stringWidth(hint)/2, cy+49);
                return;
            }
            var r = boundsOnScreen();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, !fitted() && nativeScale() >= 1
                    ? RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR
                    : RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            if (mode == Mode.REFERENCE) draw(g, proof.plane().take().reference(), r);
            else {
                draw(g, proof.display(), r);
                if (limits()) {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
                    draw(g, proof.stats().limits(), r);
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, !fitted() && nativeScale() >= 1
                            ? RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR
                            : RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                }
            }
            if (mode == Mode.SPLIT) {
                int x = divider(), y = getHeight()/2;
                var clip = (Graphics2D)g.create();
                clip.clipRect(0, 0, x, getHeight());
                draw(clip, proof.plane().take().reference(), r);
                clip.dispose();
                g.setColor(new Color(0x10000000,true));
                g.fillRect(x-2,0,5,getHeight());
                g.setColor(ACCENT);
                g.drawLine(x, 0, x, getHeight());
                g.fillOval(x-14, y-14, 28, 28);
                g.setColor(DARK);
                g.setStroke(new BasicStroke(1.8f));
                for (int d : new int[]{-1,1}) {
                    g.drawLine(x+7*d,y,x+3*d,y-4);
                    g.drawLine(x+7*d,y,x+3*d,y+4);
                }
                if (x>125) hint(g,tr("Saved PNG","原片 PNG"),18,18,false);
                if (x<getWidth()-125) hint(g,tr("Development","当前显影"),getWidth()-18,18,true);
            } else if (mode == Mode.REFERENCE) hint(g,tr("Saved PNG","原片 PNG"),18,18,false);
            if (limits()) hint(g,fmt(tr("Developed    /    Pink   any 255   %,d      Blue   all 0   %,d",
                    "显影整幅    /    粉色   有通道为 255   %,d      蓝色   全黑   %,d"),
                    proof.stats().saturated(),proof.stats().black()),18,getHeight()-43,false);
        } finally {
            g.dispose();
        }
    }
}
