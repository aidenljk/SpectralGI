package dev.spectralgi.material;

import java.awt.*;
import java.util.Locale;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.plaf.basic.BasicSliderUI;
import javax.swing.plaf.basic.BasicComboBoxUI;

final class LabStyle {
    static final boolean CHINESE = "zh".equalsIgnoreCase(System.getProperty("spectralgi.lab.lang",
            Locale.getDefault().getLanguage()));
    static final Color DEEP = new Color(0x0C1015), PANEL = new Color(0x171F26), FIELD = new Color(0x25313A),
            LINE = new Color(0x34414A), TEXT = new Color(0xEDF4F5), GRAY = new Color(0xB2C1CA),
            MINT = new Color(0x86E4C8), GOLD = new Color(0xFFC086), WARN = new Color(0xFF9E90);
    static final Font FONT = new Font(CHINESE ? "Microsoft YaHei UI" : "Segoe UI", Font.PLAIN, 13);
    static final Font MONO = new Font("Consolas", Font.PLAIN, 13);
    static String tr(String en, String zh) { return CHINESE ? zh : en; }
    static String fmt(String f, Object... args) { return String.format(Locale.ROOT, f, args); }
    static void smooth(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
    }

    static JPanel panel(LayoutManager layout) {
        JPanel p = new JPanel(layout);
        p.setBackground(PANEL);
        return p;
    }

    static JLabel label(String text, Color color) {
        var label = new JLabel(text);
        label.setForeground(color);
        label.setFont(FONT);
        return label;
    }

    static JButton button(String text, Runnable action) {
        JButton b = new JButton(text);
        b.setUI(new javax.swing.plaf.basic.BasicButtonUI());
        b.setOpaque(true);
        b.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(LINE),
                new EmptyBorder(5, 10, 5, 10)));
        b.setBackground(FIELD);
        b.setForeground(TEXT);
        b.setFont(FONT);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.addActionListener(e -> action.run());
        return b;
    }

    static void active(JButton button, boolean on) {
        button.setBackground(on ? MINT : FIELD);
        button.setForeground(on ? DEEP : TEXT);
    }

    @SuppressWarnings("serial")
    static <T> JComboBox<T> box(T[] values) {
        var combo = new JComboBox<>(values);
        combo.setBackground(FIELD);
        combo.setForeground(TEXT);
        combo.setFont(FONT);
        combo.setMaximumRowCount(16);
        combo.setBorder(BorderFactory.createLineBorder(LINE));
        combo.setUI(new BasicComboBoxUI() {
            @Override public void paintCurrentValueBackground(Graphics g, Rectangle area, boolean focus) {
                g.setColor(FIELD);
                g.fillRect(area.x, area.y, area.width, area.height);
            }
            @Override public void paintCurrentValue(Graphics raw, Rectangle area, boolean focus) {
                Graphics2D g = (Graphics2D) raw.create();
                smooth(g);
                g.clip(area);
                g.setFont(combo.getFont());
                FontMetrics m = g.getFontMetrics();
                g.setColor(TEXT);
                g.drawString(String.valueOf(combo.getSelectedItem()), area.x + 7,
                        area.y + (area.height - m.getHeight()) / 2 + m.getAscent());
                if (focus) {
                    g.setColor(MINT);
                    g.drawRect(area.x, area.y, area.width - 1, area.height - 1);
                }
                g.dispose();
            }
            @Override protected JButton createArrowButton() {
                JButton arrow = new JButton() {
                    @Override public void paintComponent(Graphics raw) {
                        var g = (Graphics2D) raw.create();
                        smooth(g);
                        int x = getWidth() / 2, y = getHeight() / 2;
                        g.setColor(GRAY);
                        g.setStroke(new BasicStroke(1.6f));
                        g.drawLine(x - 4, y - 2, x, y + 2);
                        g.drawLine(x, y + 2, x + 4, y - 2);
                        g.dispose();
                    }
                };
                arrow.setOpaque(false);
                arrow.setBorder(null);
                return arrow;
            }
        });
        combo.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> list, Object v, int i,
                                                                    boolean selected, boolean focus) {
                super.getListCellRendererComponent(list, v, i, selected, focus);
                setForeground(TEXT);
                setBackground(selected ? new Color(0x31584F) : FIELD);
                setBorder(new EmptyBorder(4, 8, 4, 6));
                return this;
            }
        });
        return combo;
    }

    static void install() {
        UIManager.put("Button.select", new Color(0x365D56));
        UIManager.put("Button.focus", new Color(0x498B89));
        UIManager.put("Button.disabledText", new Color(0x81909A));
        UIManager.put("ComboBox.selectionBackground", new Color(0x31584F));
        UIManager.put("ComboBox.selectionForeground", TEXT);
        UIManager.put("ComboBox.disabledBackground", FIELD);
        UIManager.put("ComboBox.disabledForeground", GRAY);
        UIManager.put("ScrollBar.width", 12);
    }

    static void scrollUI(JScrollPane scroll) {
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUI(new javax.swing.plaf.basic.BasicScrollBarUI() {
            private JButton spacer() {
                JButton b = new JButton();
                b.setPreferredSize(new Dimension(0, 0));
                return b;
            }
            @Override protected JButton createDecreaseButton(int orientation) { return spacer(); }
            @Override protected JButton createIncreaseButton(int orientation) { return spacer(); }
            @Override protected void paintTrack(Graphics g, JComponent c, Rectangle area) {
                g.setColor(PANEL);
                g.fillRect(area.x, area.y, area.width, area.height);
            }
            @Override protected void paintThumb(Graphics g, JComponent c, Rectangle r) {
                g.setColor(isThumbRollover() ? GRAY : LINE);
                g.fillRoundRect(r.x + 4, r.y, 6, r.height, 6, 6);
            }
        });
    }

    static void sliderUI(JSlider slider) {
        slider.setOpaque(false);
        slider.setUI(new BasicSliderUI(slider) {
            // A card may have been laid out while hidden. A pending resize
            // event must not place a thumb outside the newly visible track.
            @Override public void paint(Graphics g, JComponent c) {
                calculateGeometry();
                super.paint(g, c);
            }
            @Override public void paintTrack(Graphics g) {
                int y = trackRect.y + trackRect.height / 2;
                g.setColor(LINE);
                g.fillRect(trackRect.x, y - 1, trackRect.width, 3);
                g.setColor(slider.isEnabled() ? MINT : GRAY);
                g.fillRect(trackRect.x, y - 1, thumbRect.x + thumbRect.width / 2 - trackRect.x, 3);
            }
            @Override public void paintThumb(Graphics g) {
                var copy = (Graphics2D) g.create();
                smooth(copy);
                copy.setColor(slider.isEnabled() ? TEXT : GRAY);
                int x = thumbRect.x + thumbRect.width / 2, y = thumbRect.y + thumbRect.height / 2;
                copy.fillOval(x - 5, y - 5, 10, 10);
                copy.dispose();
            }
            @Override public void paintFocus(Graphics g) {
                g.setColor(MINT);
                g.drawRoundRect(0, 0, slider.getWidth() - 1, slider.getHeight() - 1, 5, 5);
            }
        });
    }
    private LabStyle() {}
}
