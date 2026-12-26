package dev.spectralgi.material;

import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.filechooser.FileFilter;
import javax.swing.undo.UndoManager;
import java.util.regex.Pattern;

import static dev.spectralgi.material.LabPreview.*;
import static dev.spectralgi.material.LabStyle.*;

/** An unapplied draft never replaces the program used by an exported comparison. */
@SuppressWarnings("serial")
final class PackEditor extends JPanel {
    final JTextArea text = new JTextArea(10, 24);
    final JLabel state = label("", GRAY);
    final JButton apply = button(tr("Apply", "编译应用"), this::apply);
    private final Consumer<Program> commit;
    private final Consumer<String> error;
    private final BiConsumer<LabTake.Recipe, List<Path>> restore;
    private final Path examples, output;
    private final UndoManager undo = new UndoManager();
    private String saved = "", current = "";
    private List<Path> sources = List.of();

    PackEditor(Path examples, Path output, Consumer<Program> commit, Consumer<String> error,
               BiConsumer<LabTake.Recipe, List<Path>> restore) {
        super(new BorderLayout(0, 9));
        this.commit = commit;
        this.restore = restore;
        this.examples = examples;
        this.output = output;
        this.error = error;
        setBackground(PANEL);
        text.setTabSize(4);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        text.getDocument().addUndoableEditListener(undo);
        text.registerKeyboardAction(e -> { if (undo.canUndo()) undo.undo(); },
                KeyStroke.getKeyStroke(KeyEvent.VK_Z, InputEvent.CTRL_DOWN_MASK), JComponent.WHEN_FOCUSED);
        text.registerKeyboardAction(e -> { if (undo.canRedo()) undo.redo(); },
                KeyStroke.getKeyStroke(KeyEvent.VK_Y, InputEvent.CTRL_DOWN_MASK), JComponent.WHEN_FOCUSED);
        text.setFont(MONO.deriveFont(14f));
        text.setBackground(DEEP);
        text.setForeground(TEXT);
        text.setCaretColor(MINT);
        text.setSelectionColor(new Color(0x285946));
        text.setSelectedTextColor(TEXT);
        text.setBorder(new EmptyBorder(10, 11, 10, 11));
        text.getAccessibleContext().setAccessibleName("graphics.sgi");
        text.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { changed(); }
            public void removeUpdate(DocumentEvent e) { changed(); }
            public void changedUpdate(DocumentEvent e) { changed(); }
        });
        var scroll = new JScrollPane(text);
        scrollUI(scroll);
        scroll.setBorder(BorderFactory.createLineBorder(LINE));
        add(scroll);
        var up = panel(new BorderLayout(0, 8));
        var tools = panel(new GridLayout(1, 3, 6, 0));
        tools.add(button(tr("Open", "打开"), () -> choose(false)));
        tools.add(button(tr("Append", "串联"), () -> choose(true)));
        tools.add(button(tr("Reload", "重读"), this::reload));
        up.add(tools, BorderLayout.NORTH);
        up.add(state);
        add(up, BorderLayout.NORTH);
        var lower = panel(new GridLayout(1, 2, 8, 0));
        active(apply, true);
        registerKeyboardAction(e -> apply(), KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK),
                JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT);
        apply.setToolTipText("Ctrl + Enter");
        lower.add(apply);
        lower.add(button(tr("Save .sgi copy", "另存 .sgi"), this::save));
        add(lower, BorderLayout.SOUTH);
    }

    boolean dirty() { return !text.getText().equals(saved); }
    boolean pending() { return !text.getText().equals(current); }

    private void changed() {
        state.setText((pending() ? tr("Draft", "草稿待应用") : tr("Applied", "已应用")) +
                (dirty() ? tr("  /  Unsaved", "  /  未另存") : "") + "     " + text.getLineCount() + " ln");
        state.setForeground(pending() ? GOLD : GRAY);
    }

    boolean discard() {
        return !dirty() || JOptionPane.showConfirmDialog(this, tr("Discard unsaved text?", "放弃尚未另存的代码吗？"),
                "SpectralGI", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION;
    }

    void install(Program program, List<Path> paths) {
        saved = current = program.text();
        sources = List.copyOf(paths);
        text.setText(saved);
        text.setCaretPosition(0);
        undo.discardAllEdits();
        state.setToolTipText(paths.isEmpty() ? null : paths.toString());
        changed();
    }

    void apply() {
        try {
            var p = Program.compile(text.getText());
            current = p.text();
            changed();
            commit.accept(p);
        } catch (IllegalArgumentException ex) {
            var location = Pattern.compile("Line (\\d+), column (\\d+)").matcher(ex.getMessage());
            if (location.find()) {
                int row = Integer.parseInt(location.group(1)) - 1;
                if (row >= 0 && row < text.getLineCount()) {
                    try {
                        int p = Math.min(text.getLineEndOffset(row),
                                text.getLineStartOffset(row) + Integer.parseInt(location.group(2)) - 1);
                        text.requestFocusInWindow();
                        text.select(p, Math.min(p + 1, text.getDocument().getLength()));
                    } catch (javax.swing.text.BadLocationException ignored) { /* Keep the compiler message. */ }
                }
            }
            state.setText(tr("Invalid draft. Showing last result.", "草稿未通过，保留上次结果"));
            state.setForeground(WARN);
            error.accept(ex.getMessage());
        }
    }

    boolean open(List<Path> files, boolean append) {
        try {
            if (files.isEmpty()) return false;
            for (Path file : files) {
                Path folder = LabTake.Recipe.folder(file);
                if (folder == null) continue;
                if (append || files.size() != 1) throw new IOException(tr(
                        "Open one comparison by itself. To append, select its graphics.sgi.",
                        "请单独打开一份试片。如需串联，请选择其中的 graphics.sgi。"));
                var recipe = LabTake.Recipe.read(folder);
                if (!discard()) return false;
                restore.accept(recipe, List.of(folder));
                return true;
            }
            if (!append && !discard()) return false;
            var next = LabTake.load(files);
            if (append && !text.getText().isBlank()) {
                String combined = text.getText().stripTrailing() + "\n---\n" + next.text();
                next = Program.compile(combined);
                text.setText(combined);
                current = combined;
                changed();
            } else install(next, files);
            commit.accept(next);
            return true;
        } catch (IOException | IllegalArgumentException ex) {
            error.accept(ex.getMessage());
            return false;
        }
    }

    void reload() {
        if (sources.isEmpty()) choose(false);
        else open(sources, false);
    }

    private void choose(boolean append) {
        JFileChooser picker = new JFileChooser(examples.toFile());
        if (!append) picker.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
        picker.setFileFilter(new FileFilter() {
            @Override public boolean accept(File file) {
                return file.isDirectory() || file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".sgi") ||
                        !append && file.getName().equalsIgnoreCase("material.properties");
            }
            @Override public String getDescription() {
                return append ? "*.sgi" : tr("Program or comparison", "图形包或试片") + " (*.sgi, material.properties)";
            }
        });
        picker.setMultiSelectionEnabled(true);
        if (picker.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File[] files = picker.getSelectedFiles();
        if (files.length == 0 && picker.getSelectedFile() != null) files = new File[]{picker.getSelectedFile()};
        open(Arrays.stream(files).map(File::toPath).toList(), append);
    }

    private void save() {
        try {
            var program = Program.compile(text.getText());
            Files.createDirectories(output);
            JFileChooser dialog = new JFileChooser(output.toFile());
            dialog.setSelectedFile(output.resolve("graphics.sgi").toFile());
            if (dialog.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
            Path file = dialog.getSelectedFile().toPath();
            if (!file.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".sgi"))
                file = file.resolveSibling(file.getFileName() + ".sgi");
            LabTake.writePack(file, program);
            saved = program.text();
            sources = List.of(file);
            state.setToolTipText(file.toString());
            changed();
        } catch (IOException | IllegalArgumentException ex) { error.accept(ex.toString()); }
    }

    TransferHandler drops() {
        return new TransferHandler() {
            @Override public boolean canImport(TransferSupport support) {
                return support.isDataFlavorSupported(DataFlavor.javaFileListFlavor);
            }
            @Override public boolean importData(TransferSupport support) {
                if (!canImport(support)) return false;
                try {
                    var data = (List<?>) support.getTransferable().getTransferData(DataFlavor.javaFileListFlavor);
                    return open(data.stream().map(File.class::cast).map(File::toPath).toList(), false);
                } catch (Exception ex) { error.accept(ex.toString()); return false; }
            }
        };
    }
}
