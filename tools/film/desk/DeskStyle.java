package dev.spectralgi.desk;

import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.util.Locale;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.SwingConstants;

final class DeskStyle {
    private DeskStyle() {}

    static final Color VOID = new Color(0x0c1015), INK = new Color(0x13191f), PANEL = new Color(0x192128),
            FIELD = new Color(0x25313a), EDGE = new Color(0x34414a), SOFT = new Color(0xa3b2bf),
            TEXT = new Color(0xe6edf0), ACCENT = new Color(0x8de5cc), DARK = new Color(0x092c29),
            ACTIVE = new Color(0x234841), AMBER = new Color(0xf3bf77), ERROR = new Color(0xff998b);
    static final boolean ZH = "zh".equalsIgnoreCase(System.getProperty("spectralgi.desk.lang",
            Locale.getDefault().getLanguage()));
    static final Font FONT = new Font(ZH ? "Microsoft YaHei UI" : "Segoe UI", Font.PLAIN, 13);
    static final Font MONO = new Font("Consolas", Font.PLAIN, 13);

    static String tr(String en, String zh) { return ZH ? zh : en; }
    static String fmt(String pattern, Object... args) { return String.format(Locale.ROOT, pattern, args); }
    static void smooth(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
    }

    static String label(FilmTake.Layer layer) {
        return switch (layer) {
            case COMPOSITE -> tr("Weather", "天气合成");
            case CLEAN -> tr("Denoised", "降噪");
            case RAW -> tr("Original", "原始");
            case FILE -> "EXR";
        };
    }

    static JLabel text(String value, Color color, int size, boolean bold) {
        var label = new JLabel(value);
        label.setForeground(color);
        label.setFont(FONT.deriveFont(bold ? Font.BOLD : Font.PLAIN, (float)size));
        label.putClientProperty("html.disable", true);
        return label;
    }

    static void fixedSize(JComponent c, int w, int h) {
        c.setPreferredSize(new Dimension(w, h));
        c.setMinimumSize(new Dimension(w, h));
        c.setMaximumSize(new Dimension(w, h));
    }

    /** A keyboard accessible action, also used in mutually exclusive groups. */
    static final class Button extends JButton {
        private static final long serialVersionUID = 1L;
        private boolean primary, active;
        Button(String title, Runnable action) {
            super(title);
            putClientProperty("html.disable", true);
            setOpaque(false);
            setContentAreaFilled(false);
            setFocusPainted(false);
            setBorderPainted(false);
            setRolloverEnabled(true);
            setBackground(FIELD);
            setForeground(TEXT);
            setFont(FONT.deriveFont(Font.BOLD, 12f));
            setHorizontalAlignment(SwingConstants.CENTER);
            setMargin(new Insets(0, 0, 0, 0));
            setBorder(BorderFactory.createEmptyBorder(0, 6, 0, 6));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addActionListener(e -> action.run());
            fixedSize(this, getFontMetrics(getFont()).stringWidth(title) + 26, 30);
        }
        Button primary() { primary = true; repaint(); return this; }
        void active(boolean value) {
            active = value;
            putClientProperty("selected", value);
            repaint();
        }
        @Override protected void paintComponent(Graphics raw) {
            var g = (Graphics2D)raw.create();
            smooth(g);
            Color base = primary ? ACCENT : active ? ACTIVE : FIELD;
            if (!isEnabled()) base = INK;
            else if (getModel().isPressed()) base = base.darker();
            else if (getModel().isRollover()) base = base.brighter();
            g.setColor(base);
            g.fillRoundRect(0, 0, getWidth(), getHeight(), 9, 9);
            if (hasFocus() || active) {
                g.setColor(hasFocus() ? AMBER : new Color(0x468773));
                g.drawRoundRect(0, 0, getWidth()-1, getHeight()-1, 9, 9);
            }
            g.setFont(getFont());
            g.setColor(!isEnabled() ? new Color(0x758694) : primary ? DARK : active ? ACCENT : TEXT);
            var fm = g.getFontMetrics();
            int x = (getWidth() - fm.stringWidth(getText()))/2;
            g.drawString(getText(), x, (getHeight()-fm.getHeight())/2 + fm.getAscent());
            g.dispose();
        }
    }
}
