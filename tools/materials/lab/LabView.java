package dev.spectralgi.material;

import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Path2D;
import java.awt.image.BufferedImage;
import java.util.function.BiConsumer;
import javax.swing.JComponent;

import static dev.spectralgi.material.LabPreview.*;
import static dev.spectralgi.material.LabStyle.*;

/** Picture coordinates and probe pixels share the same top-left origin. */
@SuppressWarnings("serial")
final class LabView extends JComponent {
    private final BiConsumer<Integer, Integer> pick;
    private BufferedImage after, before;
    private LabTake take;
    private int cursor = 550 - FIRST, ev, channel = 2;
    private double seam = .34;
    private boolean split, dragging;
    private final Rectangle plot = new Rectangle(), picture = new Rectangle();

    LabView(BiConsumer<Integer, Integer> pick) {
        this.pick = pick;
        setPreferredSize(new Dimension(708, 671));
        setMinimumSize(new Dimension(308, 360));
        setCursor(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));
        var mouse = new MouseAdapter() {
            @Override public void mouseMoved(MouseEvent e) {
                if (plot.contains(e.getPoint())) {
                    cursor = Math.clamp(Math.round((e.getX() - plot.x) * 470. / plot.width), 0, SAMPLES - 1);
                    repaint();
                }
                setCursor(Cursor.getPredefinedCursor(overSeam(e) ? Cursor.E_RESIZE_CURSOR : Cursor.CROSSHAIR_CURSOR));
            }
            private boolean overSeam(MouseEvent e) {
                return split && picture.contains(e.getPoint()) && Math.abs(e.getX() - divider()) <= 8;
            }
            @Override public void mousePressed(MouseEvent e) {
                if (take == null || !picture.contains(e.getPoint())) return;
                dragging = overSeam(e);
                if (dragging) return;
                int size = take.edited().size();
                int x = (e.getX() - picture.x) * size / picture.width;
                int y = (e.getY() - picture.y) * size / picture.height;
                if (take.edited().valid(x, y)) pick.accept(x, y);
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (dragging) {
                    seam = Math.clamp((e.getX() - picture.x) / (double) picture.width, .04, .96);
                    repaint();
                } else mouseMoved(e);
            }
            @Override public void mouseReleased(MouseEvent e) { dragging = false; }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
    }

    void showTake(LabTake result) {
        if (take == null || take.edited() != result.edited()) after = result.edited().display(ev);
        if (take == null || take.base() != result.base()) before = result.base().display(ev);
        take = result;
        repaint();
    }

    void exposure(int tenths) {
        if (ev == tenths) return;
        ev = tenths;
        if (take != null) {
            after = take.edited().display(ev);
            before = take.base().display(ev);
            repaint();
        }
    }

    void compare(boolean enabled) { split = enabled; dragging = false; repaint(); }
    void channel(int index) { channel = index; repaint(); }
    Rectangle sampleBounds() { return new Rectangle(picture); }
    int divider() { return picture.x + (int) Math.round(picture.width * seam); }

    @Override protected void paintComponent(Graphics raw) {
        var g = (Graphics2D) raw.create();
        try {
            smooth(g);
            int w = getWidth(), h = getHeight();
            g.setColor(DEEP);
            g.fillRect(0, 0, w, h);
            if (take == null) return;
            int footer = Math.clamp(h * 31 / 100, 152, 235);
            int space = Math.max(24, h - footer);
            int side = Math.max(1, Math.min(w - 28, space - 30));
            picture.setBounds((w - side) / 2, (space - side) / 2, side, side);
            drawPicture(g, w, space);
            drawPlot(g, w, space, h);
        } finally { g.dispose(); }
    }

    private void drawPicture(Graphics2D g, int width, int height) {
        int x = picture.x, y = picture.y, size = picture.width;
        g.setPaint(new RadialGradientPaint(width / 2f, height * .42f, Math.max(size, 1),
                new float[]{0, .73f, 1}, new Color[]{new Color(0x344048), new Color(0x171F25), DEEP}));
        g.fillRect(0, 0, width, height);
        var edited = (Graphics2D) g.create();
        if (split) edited.clipRect(divider(), y, x + size - divider(), size);
        edited.drawImage(after, x, y, size, size, null);
        edited.dispose();
        if (split) {
            var copy = (Graphics2D) g.create();
            copy.clipRect(x, y, divider() - x, size);
            copy.drawImage(before, x, y, size, size, null);
            copy.dispose();
            g.setColor(new Color(255, 255, 255, 185));
            g.drawLine(divider(), y, divider(), y + size);
            g.fillRoundRect(divider() - 3, y + size / 2 - 13, 7, 26, 6, 6);
        }
        g.setFont(FONT.deriveFont(Font.BOLD, 12f));
        if (split) stamp(g, tr("A   Original", "A   原材"), 14, 14, GOLD, false);
        stamp(g, tr("B   Applied", "B   应用后"), width - 14, 14, MINT, true);
        var p = take.point();
        int n = take.edited().size();
        int px = x + (int) ((p.x() + .5) * size / n), py = y + (int) ((p.y() + .5) * size / n);
        g.setStroke(new BasicStroke(3f));
        g.setColor(DEEP);
        g.drawOval(px - 5, py - 5, 10, 10);
        g.setStroke(new BasicStroke(1.4f));
        g.setColor(Color.WHITE);
        g.drawOval(px - 5, py - 5, 10, 10);
        g.setFont(MONO);
        stamp(g, fmt("%d, %d", p.x(), p.y()), 14, height - 36, TEXT, false);
        if (width >= 402) stamp(g, fmt("%d px   %d bands   %+.1f EV", n, take.edited().bands(), ev / 10.),
                width - 14, height - 36, TEXT, true);
    }

    private static void stamp(Graphics2D g, String text, int x, int y, Color color, boolean right) {
        int w = g.getFontMetrics().stringWidth(text) + 18;
        if (right) x -= w;
        g.setColor(new Color(8, 14, 19, 200));
        g.fillRoundRect(x, y, w, 24, 8, 8);
        g.setColor(color);
        g.drawString(text, x + 9, y + 16);
    }

    private void drawPlot(Graphics2D g, int width, int top, int bottom) {
        g.setStroke(new BasicStroke(1f));
        g.setColor(LINE);
        g.drawLine(0, top, width, top);
        int w = Math.max(1, width - 56);
        plot.setBounds(28, top + 46, w, Math.max(15, bottom - top - 101));
        int base = plot.y + plot.height;
        g.setFont(MONO);
        g.setColor(GRAY);
        g.drawString(fmt("%d nm", FIRST + cursor), 20, top + 25);
        int col = width < 515 ? 111 : 150;
        int start = width < 515 ? 97 : 124;
        legend(g, start, top + 25, GOLD, "A", take.reference());
        legend(g, start + col, top + 25, MINT, "B", take.point());
        double peak = 0;
        for (int j = 0; j < SAMPLES; j++)
            peak = Math.max(peak, Math.max(take.point().channel(channel, j), take.reference().channel(channel, j)));
        if (width >= 560) {
            String max = fmt("MAX  %.5g", peak);
            g.setColor(GRAY);
            g.drawString(max, width - 22 - g.getFontMetrics().stringWidth(max), top + 25);
        }
        g.setFont(MONO.deriveFont(12f));
        for (int wave : new int[]{360, 450, 550, 650, 750, 830}) {
            int x = plot.x + (wave - FIRST) * w / (SAMPLES - 1);
            g.setColor(FIELD);
            g.drawLine(x, plot.y, x, base);
            g.setColor(GRAY);
            g.drawString(Integer.toString(wave), x - 9, base + 17);
        }
        g.setColor(LINE);
        g.drawLine(plot.x, base, plot.x + w, base);
        if (peak > 0) {
            drawLine(g, take.reference(), GOLD, peak, true);
            drawLine(g, take.point(), MINT, peak, false);
        }
        int cross = plot.x + cursor * w / (SAMPLES - 1);
        g.setColor(GRAY);
        g.setStroke(new BasicStroke(1));
        g.drawLine(cross, plot.y - 3, cross, base);
        g.setFont(MONO);
        g.setColor(MINT);
        g.drawString("RGB   " + take.point().rgb(), 20, bottom - 12);
        String label = tr("Linear at 1 nm", "1 nm 线性读数");
        g.setFont(FONT.deriveFont(12f));
        if (width >= 422) {
            g.setColor(GRAY);
            g.drawString(label, width - 20 - g.getFontMetrics().stringWidth(label), bottom - 12);
        }
    }

    private void legend(Graphics2D g, int x, int y, Color color, String label, Probe p) {
        g.setColor(color);
        g.drawString(label + fmt("  %.5g", p.channel(channel, cursor)), x, y);
    }

    private void drawLine(Graphics2D g, Probe p, Color color, double peak, boolean dashed) {
        Path2D curve = new Path2D.Double();
        for (int i = 0; i < SAMPLES; i++) {
            double x = plot.x + i * (double) plot.width / (SAMPLES - 1);
            double y = plot.y + plot.height * (1. - p.channel(channel, i) / peak);
            if (i == 0) curve.moveTo(x, y);
            else curve.lineTo(x, y);
        }
        g.setColor(color);
        g.setStroke(dashed ? new BasicStroke(1.75f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND,
                1f, new float[]{4, 5}, 0) : new BasicStroke(1.75f));
        g.draw(curve);
    }
}
