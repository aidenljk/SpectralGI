package dev.spectralgi.desk;

import java.awt.Color;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Polygon;
import javax.swing.JComponent;
import javax.swing.JSlider;
import javax.swing.plaf.basic.BasicSliderUI;
import static dev.spectralgi.desk.DeskStyle.*;

/** A four-bin-per-stop linear-light histogram. Fold the two tails at
 * the visible ends and use square-root counts so sparse lights are visible. */
final class FilmGraph extends JComponent {
    private static final long serialVersionUID = 1L;
    private static final int LO = -16, HI = 8, COUNT = FrameStats.PER_STOP * (HI - LO);
    private final int[] bars = new int[COUNT];
    private int maximum;

    FilmGraph() {
        setToolTipText(tr("Linear Y before exposure, log2 along X, square root of pixel counts along Y",
                "显影前线性亮度 Y。横轴为 log₂ Y，纵轴为像素数的平方根，两端计入超出范围的像素"));
    }

    void show(FrameStats stats) {
        maximum = 0;
        java.util.Arrays.fill(bars, 0);
        int offset = (FrameStats.RANGE + LO) * FrameStats.PER_STOP;
        for (int i = 0; i < stats.bins().length; ++i) {
            int bin = Math.clamp(i-offset, 0, COUNT-1);
            bars[bin] += stats.bins()[i];
            maximum = Math.max(maximum, bars[bin]);
        }
        repaint();
    }

    @Override protected void paintComponent(Graphics raw) {
        var g = (Graphics2D)raw.create();
        smooth(g);
        int w = getWidth(), h = getHeight()-19, end = w-7;
        g.setColor(INK);
        g.fillRoundRect(0, 0, w, h+1, 10, 10);
        g.setFont(MONO.deriveFont(11f));
        for (int mark = LO; mark <= HI; mark += 4) {
            int x = 6 + (mark-LO)*(end-6)/(HI-LO);
            g.setColor(mark == 0 ? new Color(0x54706d) : FIELD);
            g.drawLine(x, 5, x, h-1);
            String label = (mark > 0 ? "+" : "") + mark;
            int size = g.getFontMetrics().stringWidth(label);
            g.setColor(SOFT);
            g.drawString(label, Math.max(0, Math.min(w-size, x-size/2)), h+15);
        }
        if (maximum > 0) {
            Polygon trace = new Polygon();
            trace.addPoint(6,h);
            for (int i = 0; i < COUNT; ++i) {
                int x = (int)Math.round(6+(i+.5)*(end-6)/COUNT);
                int y = h - (int)Math.round((h-6)*Math.sqrt((double)bars[i]/maximum));
                trace.addPoint(x, y);
            }
            trace.addPoint(end,h);
            g.setColor(new Color(0x7066d2b8,true));
            g.fillPolygon(trace);
            g.setColor(ACCENT);
            g.drawPolyline(trace.xpoints, trace.ypoints, trace.npoints);
        }
        g.dispose();
    }

    static JSlider exposure() {
        JSlider value = new JSlider(-96, 96, 0);
        value.setOpaque(false);
        value.setUI(new BasicSliderUI(value) {
            @Override protected java.awt.Dimension getThumbSize() { return new java.awt.Dimension(15,15); }
            @Override public void paintTrack(Graphics raw) {
                var g = (Graphics2D)raw.create();
                smooth(g);
                int y = trackRect.y+trackRect.height/2, x = xPositionForValue(0);
                g.setColor(EDGE);
                g.fillRoundRect(trackRect.x, y-2, trackRect.width, 4, 4, 4);
                g.setColor(SOFT);
                for (int stop : new int[]{-96,-48,0,48,96}) g.fillRect(xPositionForValue(stop), y-5, 1, 10);
                if (slider.isEnabled()) {
                    g.setColor(ACCENT);
                    int e = xPositionForValue(slider.getValue());
                    g.fillRect(Math.min(x,e), y-2, Math.abs(e-x), 4);
                }
                g.dispose();
            }
            @Override public void paintThumb(Graphics raw) {
                var g = (Graphics2D)raw.create();
                smooth(g);
                g.setColor(slider.isEnabled() ? ACCENT : SOFT);
                g.fillOval(thumbRect.x, thumbRect.y, thumbRect.width, thumbRect.height);
                g.dispose();
            }
            @Override public void paintFocus(Graphics raw) {
                raw.setColor(AMBER);
                raw.drawRect(0,0,slider.getWidth()-1,slider.getHeight()-1);
            }
        });
        value.getAccessibleContext().setAccessibleName(tr("Exposure in twelfths of one stop", "曝光，每步十二分之一档"));
        return value;
    }
}
