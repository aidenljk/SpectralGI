package dev.spectralgi.material;

import dev.spectralgi.api.Pigment;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import javax.swing.*;

import static dev.spectralgi.material.LabPreview.*;
import static dev.spectralgi.material.LabStyle.*;

@SuppressWarnings("serial")
final class LabControls extends JPanel {
    private static final String[] NAMES = {"中性底色", "橡树", "云杉", "松树", "干橡叶", "枯草", "松木", "风化雪松",
            "红砖", "混凝土", "方解石", "石英", "砂", "湿砂", "雪", "炭黑", "孔雀石", "青金石", "黄赭石",
            "熟赭石", "棕土", "白棉", "地衣", "锈", "炉渣砖", "石英砂", "玄武岩", "凝灰岩", "芦苇", "天竺葵",
            "矮牵牛", "三色堇", "铁", "金", "铝", "铬", "铜", "铅", "铂", "银"};
    private static final String[] ELEMENTS = {"Iron", "Gold", "Aluminium", "Chromium", "Copper", "Lead", "Platinum", "Silver"};

    private static String[] materials() {
        String[] items = new String[NAMES.length];
        for (int i = 0; i < 32; i++) {
            String name = Pigment.fromCode(i).name().replace('_', ' ').toLowerCase(Locale.ROOT);
            items[i] = fmt("%02d    %s", i, tr(name, NAMES[i]));
        }
        for (int i = 0; i < 8; i++)
            items[32 + i] = fmt("%d   %s   %s", 230 + i, METALS[i], tr(ELEMENTS[i], NAMES[32 + i]));
        return items;
    }

    final JComboBox<String> material = box(materials());
    final JComboBox<String> shape = box(new String[]{tr("Sphere", "材质球"), tr("Plane", "正面平板")});
    final JComboBox<Quality> quality = box(Quality.values());
    final JButton chip = button("", this::choose);
    final JSlider rough, water, pile, grain, direction, height, fill, exposure;
    private final Runnable changed;
    private final IntConsumer display;
    private Tint tint;
    private boolean loading;
    private int row;

    LabControls(Runnable request, IntConsumer display) {
        super(new GridBagLayout());
        setBackground(PANEL);
        this.changed = request;
        this.display = display;
        field(tr("Sample", "材料"), material);
        material.addActionListener(e -> {
            if (loading) return;
            var s = setup();
            setSetup(new Setup(s.id(), Tint.reference(s.id()), s.rough(), s.water(), s.pile(), s.grain(),
                    s.azimuth(), s.altitude(), s.plane(), s.fill()));
            changed.run();
        });
        field(tr("Base tint", "材质底色"), chip);
        field(tr("Shape", "试样形状"), shape);
        shape.addActionListener(e -> request());
        rough = slider(tr("Roughness", "粗糙度"), 5, 100, v -> fmt("%.2f", v / 100.));
        water = percent(tr("Water coat", "水膜覆盖"));
        pile = percent(tr("Pile", "绒面覆盖"));
        grain = percent(tr("Wood grain", "木纤维"));
        direction = slider(tr("Azimuth", "主灯方位"), -180, 180, n -> n + "°");
        height = slider(tr("Elevation", "主灯仰角"), -85, 85, n -> n + "°");
        fill = percent(tr("Fill lights", "辅助灯"));
        exposure = slider(tr("Display EV", "显示曝光"), -60, 60, v -> fmt("%+.1f", v / 10.));
        field(tr("Sampling", "预览精度"), quality);
        quality.addActionListener(e -> request());
        var reset = button(tr("Reset studio", "恢复试光默认值"), () -> {
            setSetup(Setup.defaults(id()));
            exposure.setValue(0);
            changed.run();
        });
        field("", reset);
    }

    private void request() { if (!loading) changed.run(); }

    private void field(String name, JComponent value) {
        var text = label(name, GRAY);
        text.setLabelFor(value);
        if (!name.isBlank()) value.getAccessibleContext().setAccessibleName(name);
        var c = new GridBagConstraints();
        c.gridy = row++;
        c.gridx = 0;
        c.insets = new Insets(4, 0, 4, 10);
        c.anchor = GridBagConstraints.WEST;
        add(text, c);
        c.gridx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.insets.right = 0;
        c.weightx = 1;
        add(value, c);
    }

    private JSlider percent(String name) { return slider(name, 0, 100, v -> v + "%"); }

    private JSlider slider(String title, int min, int max, IntFunction<String> format) {
        int start = Math.max(0, min);
        JSlider value = new JSlider(min, max, start);
        value.setPreferredSize(new Dimension(122, 24));
        value.getAccessibleContext().setAccessibleName(title);
        sliderUI(value);
        var readout = label(format.apply(start), TEXT);
        readout.setFont(MONO);
        readout.setPreferredSize(new Dimension(48, 20));
        readout.setHorizontalAlignment(SwingConstants.RIGHT);
        var line = panel(new java.awt.BorderLayout(8, 0));
        line.add(value);
        line.add(readout, java.awt.BorderLayout.EAST);
        field(title, line);
        value.addChangeListener(e -> {
            readout.setText(format.apply(value.getValue()));
            if (loading) return;
            if (value == exposure) {
                display.accept(value.getValue());
                return;
            }
            if ((value == grain || value == pile) && value.getValue() > 0) {
                loading = true;
                (value == grain ? pile : grain).setValue(0);
                loading = false;
            }
            if (!value.getValueIsAdjusting()) request();
        });
        return value;
    }

    private int id() {
        int i = material.getSelectedIndex();
        return i < 32 ? i : 230 + i - 32;
    }

    private void choose() {
        var selected = JColorChooser.showDialog(this, tr("Base tint", "选择材质底色"), tint.chip());
        if (selected != null) {
            setTint(Tint.from(selected));
            request();
        }
    }

    private void setTint(Tint color) {
        tint = color;
        Color rgb = color.chip();
        chip.setBackground(rgb);
        chip.setForeground(rgb.getRed() + 2 * rgb.getGreen() + rgb.getBlue() > 530 ? DEEP : TEXT);
        chip.setText(fmt("#%06X", rgb.getRGB() & 0xffffff));
        chip.setToolTipText(fmt("Linear RGB   %.5f   %.5f   %.5f", tint.r(), tint.g(), tint.b()));
    }

    void setSetup(Setup s) {
        loading = true;
        try {
            material.setSelectedIndex(s.id() >= 230 ? s.id() - 230 + 32 : s.id());
            setTint(s.tint());
            rough.setValue(s.rough());
            water.setValue(s.water());
            pile.setEnabled(s.id() < 32);
            grain.setEnabled(s.id() < 32);
            pile.setValue(s.pile());
            grain.setValue(s.grain());
            direction.setValue(s.azimuth());
            height.setValue(s.altitude());
            shape.setSelectedIndex(s.plane() ? 1 : 0);
            fill.setValue(s.fill());
        } finally { loading = false; }
    }

    Setup setup() {
        boolean metal = id() >= 230;
        return new Setup(id(), tint, rough.getValue(), water.getValue(), metal ? 0 : pile.getValue(),
                metal ? 0 : grain.getValue(), direction.getValue(), height.getValue(),
                shape.getSelectedIndex() == 1, fill.getValue());
    }
}
