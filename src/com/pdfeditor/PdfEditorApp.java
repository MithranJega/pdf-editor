package com.pdfeditor;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Interactive PDF text editor.
 *
 * <p>Workflow: <b>Open</b> a PDF &rarr; drag a rectangle over the text you want to change &rarr;
 * type the replacement text in the right-hand panel &rarr; <b>Export</b>. Each edit covers the
 * original region and draws your text on top, mirroring how tools like Sejda handle text edits.</p>
 */
public class PdfEditorApp extends JFrame {

    private static final double[] ZOOM_STEPS = {0.5, 0.65, 0.8, 1.0, 1.25, 1.5, 2.0};

    private PDDocument document;
    private File currentFile;

    private final List<EditBox> boxes = new ArrayList<>();
    private final List<PagePanel> pagePanels = new ArrayList<>();
    private final List<BufferedImage> pageImages = new ArrayList<>();

    /** Every glyph of the current PDF, for detecting font/size/text under a selection. */
    private List<TextExtractor.Glyph> glyphs = new ArrayList<>();

    /** Detects text/font/size/colours under a selection; rebuilt when a PDF is opened. */
    private BoxDetector detector = new BoxDetector(new ArrayList<>(), new ArrayList<>());

    private EditBox selectedBox;
    private double zoom = 1.0;

    // Undo/redo: each entry is a full deep-copied snapshot of the boxes list.
    private static final int UNDO_LIMIT = 200;
    private final Deque<List<EditBox>> undoStack = new ArrayDeque<>();
    private final Deque<List<EditBox>> redoStack = new ArrayDeque<>();
    /** True while a run of consecutive text keystrokes is being coalesced into one undo step. */
    private boolean textEditingActive = false;

    private final JPanel pagesContainer = new JPanel();
    private final JLabel statusLabel = new JLabel("Open a PDF to begin.");

    // --- Right-hand properties panel controls ---
    private final JTextArea textArea = new JTextArea(4, 18);
    private final JCheckBox autoFontCheck = new JCheckBox("Auto-fit size", true);
    private final JSpinner fontSizeSpinner = new JSpinner(new SpinnerNumberModel(11.0, 4.0, 200.0, 0.5));
    private final JComboBox<EditBox.FontFamily> fontFamilyCombo =
            new JComboBox<>(EditBox.FontFamily.values());
    private final JLabel detectedFontLabel = new JLabel(" ");
    private final JCheckBox boldCheck = new JCheckBox("Bold");
    private final JComboBox<EditBox.Align> alignCombo = new JComboBox<>(EditBox.Align.values());
    private final JButton textColorButton = new JButton("Text colour");
    private final JButton fillColorButton = new JButton("Cover colour");
    private final JButton deleteButton = new JButton("Delete box");

    private boolean updatingFields = false;

    public PdfEditorApp() {
        super("PDF Editor — select a region, replace the text");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setSize(1200, 850);
        setLocationRelativeTo(null);

        setLayout(new BorderLayout());
        add(buildToolBar(), BorderLayout.NORTH);

        pagesContainer.setLayout(new BoxLayout(pagesContainer, BoxLayout.Y_AXIS));
        pagesContainer.setBackground(new Color(90, 90, 90));
        JScrollPane scroll = new JScrollPane(pagesContainer);
        scroll.getVerticalScrollBar().setUnitIncrement(20);
        add(scroll, BorderLayout.CENTER);

        add(buildPropertiesPanel(), BorderLayout.EAST);

        statusLabel.setBorder(BorderFactory.createEmptyBorder(4, 8, 4, 8));
        add(statusLabel, BorderLayout.SOUTH);

        installShortcuts();
        setPropertiesEnabled(false);
    }

    /** Global Ctrl+Z / Ctrl+Y (and Ctrl+Shift+Z) shortcuts, active even while typing. */
    private void installShortcuts() {
        JComponent root = getRootPane();
        InputMap im = root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
        ActionMap am = root.getActionMap();
        int ctrl = InputEvent.CTRL_DOWN_MASK;

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_Z, ctrl), "undo");
        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_Y, ctrl), "redo");
        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_Z, ctrl | InputEvent.SHIFT_DOWN_MASK), "redo");

        am.put("undo", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { undo(); }
        });
        am.put("redo", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { redo(); }
        });
    }

    // ---------------------------------------------------------------- UI build

    private JToolBar buildToolBar() {
        JToolBar bar = new JToolBar();
        bar.setFloatable(false);

        JButton open = new JButton("Open PDF…");
        open.addActionListener(e -> onOpen());

        JButton export = new JButton("Export PDF…");
        export.addActionListener(e -> onExport());

        JButton zoomOut = new JButton("−");
        zoomOut.addActionListener(e -> stepZoom(-1));
        JButton zoomIn = new JButton("+");
        zoomIn.addActionListener(e -> stepZoom(+1));

        bar.add(open);
        bar.add(export);
        bar.addSeparator();
        bar.add(new JLabel(" Zoom "));
        bar.add(zoomOut);
        bar.add(zoomIn);
        bar.addSeparator();
        JLabel hint = new JLabel(" Click text to edit it (font & size auto-detected)  •  drag for a custom area  •  Ctrl+Z undo  ");
        hint.setForeground(new Color(60, 60, 60));
        bar.add(hint);
        return bar;
    }

    private JPanel buildPropertiesPanel() {
        JPanel panel = new JPanel();
        panel.setLayout(new BorderLayout());
        panel.setPreferredSize(new Dimension(280, 0));
        panel.setBorder(BorderFactory.createTitledBorder("Selected edit"));

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 6, 4, 6);
        c.fill = GridBagConstraints.HORIZONTAL;
        c.gridx = 0;
        c.gridy = 0;
        c.weightx = 1;
        c.gridwidth = 2;

        form.add(new JLabel("Replacement text:"), c);
        c.gridy++;
        textArea.setLineWrap(true);
        textArea.setWrapStyleWord(true);
        textArea.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 14));
        JScrollPane textScroll = new JScrollPane(textArea);
        form.add(textScroll, c);

        c.gridy++;
        form.add(autoFontCheck, c);

        c.gridy++;
        c.gridwidth = 1;
        form.add(new JLabel("Font size:"), c);
        c.gridx = 1;
        form.add(fontSizeSpinner, c);

        c.gridx = 0;
        c.gridy++;
        c.gridwidth = 2;
        form.add(new JLabel("Font family:"), c);
        c.gridy++;
        form.add(fontFamilyCombo, c);

        c.gridy++;
        detectedFontLabel.setFont(detectedFontLabel.getFont().deriveFont(Font.ITALIC, 11f));
        detectedFontLabel.setForeground(new Color(0, 120, 60));
        form.add(detectedFontLabel, c);

        c.gridy++;
        form.add(boldCheck, c);

        c.gridy++;
        form.add(new JLabel("Alignment:"), c);
        c.gridy++;
        form.add(alignCombo, c);

        c.gridy++;
        form.add(textColorButton, c);
        c.gridy++;
        form.add(fillColorButton, c);
        c.gridy++;
        form.add(Box.createVerticalStrut(8), c);
        c.gridy++;
        form.add(deleteButton, c);

        panel.add(form, BorderLayout.NORTH);

        wirePropertyListeners();
        return panel;
    }

    private void wirePropertyListeners() {
        textArea.getDocument().addDocumentListener(new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { pushText(); }
            public void removeUpdate(DocumentEvent e) { pushText(); }
            public void changedUpdate(DocumentEvent e) { pushText(); }
        });

        autoFontCheck.addActionListener(e -> {
            if (updatingFields || selectedBox == null) {
                return;
            }
            beginDiscreteEdit();
            fontSizeSpinner.setEnabled(!autoFontCheck.isSelected());
            selectedBox.setFontSize(autoFontCheck.isSelected()
                    ? 0f : ((Number) fontSizeSpinner.getValue()).floatValue());
            repaintPages();
        });

        fontSizeSpinner.addChangeListener(e -> {
            if (updatingFields || selectedBox == null || autoFontCheck.isSelected()) {
                return;
            }
            beginDiscreteEdit();
            selectedBox.setFontSize(((Number) fontSizeSpinner.getValue()).floatValue());
            repaintPages();
        });

        fontFamilyCombo.addActionListener(e -> {
            if (updatingFields || selectedBox == null) {
                return;
            }
            beginDiscreteEdit();
            selectedBox.setFontFamily((EditBox.FontFamily) fontFamilyCombo.getSelectedItem());
            selectedBox.setFontName(null); // manual choice overrides the detected exact font
            detectedFontLabel.setText(" ");
            repaintPages();
        });

        boldCheck.addActionListener(e -> {
            if (updatingFields || selectedBox == null) {
                return;
            }
            beginDiscreteEdit();
            selectedBox.setBold(boldCheck.isSelected());
            repaintPages();
        });

        alignCombo.addActionListener(e -> {
            if (updatingFields || selectedBox == null) {
                return;
            }
            beginDiscreteEdit();
            selectedBox.setAlign((EditBox.Align) alignCombo.getSelectedItem());
            repaintPages();
        });

        textColorButton.addActionListener(e -> {
            if (selectedBox == null) {
                return;
            }
            Color picked = JColorChooser.showDialog(this, "Text colour", selectedBox.getTextColor());
            if (picked != null) {
                beginDiscreteEdit();
                selectedBox.setTextColor(picked);
                updateColorSwatches();
                repaintPages();
            }
        });

        fillColorButton.addActionListener(e -> {
            if (selectedBox == null) {
                return;
            }
            Color picked = JColorChooser.showDialog(this, "Cover colour", selectedBox.getFillColor());
            if (picked != null) {
                beginDiscreteEdit();
                selectedBox.setFillColor(picked);
                updateColorSwatches();
                repaintPages();
            }
        });

        deleteButton.addActionListener(e -> deleteSelected());
    }

    private void pushText() {
        if (updatingFields || selectedBox == null) {
            return;
        }
        // Coalesce a burst of typing into a single undo step.
        if (!textEditingActive) {
            pushUndo();
            textEditingActive = true;
        }
        selectedBox.setText(textArea.getText());
        repaintPages();
    }

    // ---------------------------------------------------------------- actions

    private void onOpen() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileFilter(new FileNameExtensionFilter("PDF files", "pdf"));
        if (currentFile != null) {
            chooser.setCurrentDirectory(currentFile.getParentFile());
        }
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
            openPdf(chooser.getSelectedFile());
        }
    }

    public void openPdf(File file) {
        try {
            closeDocument();
            currentFile = file;
            document = PDDocument.load(file);
            boxes.clear();
            undoStack.clear();
            redoStack.clear();
            textEditingActive = false;
            selectedBox = null;
            renderPages();
            try {
                glyphs = new TextExtractor().extract(document);
            } catch (Exception ex) {
                glyphs = new ArrayList<>();
            }
            detector = new BoxDetector(glyphs, pageImages);
            setPropertiesEnabled(false);
            statusLabel.setText("Loaded: " + file.getName()
                    + "  (" + document.getNumberOfPages() + " page(s), "
                    + glyphs.size() + " glyphs) — click any text to edit it");
        } catch (Exception ex) {
            error("Could not open PDF", ex);
        }
    }

    private void renderPages() throws Exception {
        pagesContainer.removeAll();
        pagePanels.clear();
        pageImages.clear();

        PDFRenderer renderer = new PDFRenderer(document);
        for (int i = 0; i < document.getNumberOfPages(); i++) {
            BufferedImage img = renderer.renderImageWithDPI(i, PagePanel.RENDER_DPI, ImageType.RGB);
            pageImages.add(img);

            PagePanel panel = new PagePanel(this, i, img, boxes);
            panel.setZoom(zoom);
            panel.setAlignmentX(Component.CENTER_ALIGNMENT);
            pagePanels.add(panel);

            JPanel wrapper = new JPanel(new FlowLayout(FlowLayout.CENTER, 0, 10));
            wrapper.setOpaque(false);
            wrapper.add(panel);
            wrapper.setAlignmentX(Component.CENTER_ALIGNMENT);
            pagesContainer.add(wrapper);
        }
        pagesContainer.revalidate();
        pagesContainer.repaint();
    }

    private void onExport() {
        if (document == null) {
            return;
        }
        if (boxes.isEmpty()) {
            JOptionPane.showMessageDialog(this, "No edits to export yet.");
            return;
        }
        JFileChooser chooser = new JFileChooser();
        chooser.setFileFilter(new FileNameExtensionFilter("PDF files", "pdf"));
        String base = currentFile.getName().replaceFirst("\\.pdf$", "");
        chooser.setSelectedFile(new File(currentFile.getParentFile(), base + "-edited.pdf"));
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File out = chooser.getSelectedFile();
        if (!out.getName().toLowerCase().endsWith(".pdf")) {
            out = new File(out.getParentFile(), out.getName() + ".pdf");
        }

        // Export from a FRESH copy of the original so edits are never applied twice.
        try (PDDocument fresh = PDDocument.load(currentFile)) {
            new PdfExporter().export(fresh, boxes, out);
            statusLabel.setText("Exported: " + out.getName());
            JOptionPane.showMessageDialog(this, "Saved:\n" + out.getAbsolutePath());
        } catch (Exception ex) {
            error("Export failed", ex);
        }
    }

    private void deleteSelected() {
        if (selectedBox == null) {
            return;
        }
        beginDiscreteEdit();
        boxes.remove(selectedBox);
        selectedBox = null;
        setPropertiesEnabled(false);
        repaintPages();
    }

    // ---------------------------------------------------------------- undo/redo

    private List<EditBox> snapshotBoxes() {
        List<EditBox> copy = new ArrayList<>(boxes.size());
        for (EditBox b : boxes) {
            copy.add(new EditBox(b));
        }
        return copy;
    }

    /** Record the current state as a restore point before a mutating action. */
    private void pushUndo() {
        undoStack.push(snapshotBoxes());
        if (undoStack.size() > UNDO_LIMIT) {
            undoStack.removeLast();
        }
        redoStack.clear();
    }

    private void restore(List<EditBox> state) {
        boxes.clear();
        for (EditBox b : state) {
            boxes.add(new EditBox(b));
        }
        selectedBox = null;
        textEditingActive = false;
        updatingFields = true;
        try {
            textArea.setText("");
        } finally {
            updatingFields = false;
        }
        setPropertiesEnabled(false);
        repaintPages();
    }

    private void undo() {
        if (undoStack.isEmpty()) {
            statusLabel.setText("Nothing to undo.");
            return;
        }
        redoStack.push(snapshotBoxes());
        restore(undoStack.pop());
        statusLabel.setText("Undo  (" + boxes.size() + " edit box(es))");
    }

    private void redo() {
        if (redoStack.isEmpty()) {
            statusLabel.setText("Nothing to redo.");
            return;
        }
        undoStack.push(snapshotBoxes());
        restore(redoStack.pop());
        statusLabel.setText("Redo  (" + boxes.size() + " edit box(es))");
    }

    /** Snapshot before a discrete (non-typing) change, and end any text-edit coalescing run. */
    private void beginDiscreteEdit() {
        textEditingActive = false;
        pushUndo();
    }

    // -------------------------------------------- text-aware box creation

    /**
     * User clicked (no drag) on the page: snap a box to the text under the cursor and load its
     * existing text, font, size and colours — so it can be edited inline like Sejda. If there is
     * no text there, start an empty box for adding new text.
     */
    public void createBoxFromClick(int page, double px, double py) {
        Rectangle2D.Double rect = detector.textRunRect(page, px, py);
        if (rect == null) {
            EditBox box = new EditBox(page, new Rectangle2D.Double(px, py, 170, 30));
            addBox(box); // empty box with auto-fit defaults for new text
            return;
        }
        EditBox box = new EditBox(page, rect);
        detector.detectAndApply(box);
        addBox(box);
    }

    /** User dragged a custom rectangle: use it, auto-detecting any text inside. */
    public void createBoxFromDrag(int page, Rectangle2D.Double rect) {
        EditBox box = new EditBox(page, rect);
        detector.detectAndApply(box);
        addBox(box);
    }

    // ------------------------------------------------------- box selection API

    /** Adds a fully-prepared box, records undo, selects it and focuses the text field. */
    public void addBox(EditBox box) {
        pushUndo();
        boxes.add(box);
        selectBox(box);
        textArea.requestFocusInWindow();
    }

    /** Called by a {@link PagePanel} when the user clicks an existing box. */
    public void selectBox(EditBox box) {
        selectedBox = box;
        textEditingActive = false; // start a fresh text-edit undo group for this box
        setPropertiesEnabled(true);
        loadFieldsFromBox(box);
        repaintPages();
    }

    public EditBox getSelectedBox() {
        return selectedBox;
    }

    private void loadFieldsFromBox(EditBox b) {
        updatingFields = true;
        try {
            textArea.setText(b.getText());
            autoFontCheck.setSelected(b.isAutoFont());
            fontSizeSpinner.setEnabled(!b.isAutoFont());
            fontSizeSpinner.setValue((double) (b.isAutoFont() ? 11f : b.getFontSize()));
            fontFamilyCombo.setSelectedItem(b.getFontFamily());
            detectedFontLabel.setText(b.getFontName() != null
                    ? "detected: " + b.getFontName() : " ");
            boldCheck.setSelected(b.isBold());
            alignCombo.setSelectedItem(b.getAlign());
            updateColorSwatches();
        } finally {
            updatingFields = false;
        }
    }

    private void updateColorSwatches() {
        if (selectedBox == null) {
            return;
        }
        textColorButton.setForeground(selectedBox.getTextColor());
        fillColorButton.setBackground(selectedBox.getFillColor());
    }

    private void setPropertiesEnabled(boolean enabled) {
        for (Component comp : new Component[] {
                textArea, autoFontCheck, fontSizeSpinner, fontFamilyCombo,
                boldCheck, alignCombo, textColorButton, fillColorButton, deleteButton}) {
            comp.setEnabled(enabled);
        }
        if (enabled && selectedBox != null) {
            fontSizeSpinner.setEnabled(!selectedBox.isAutoFont());
        }
    }

    // ---------------------------------------------------------------- helpers

    private void stepZoom(int dir) {
        int idx = 3; // default 1.0
        for (int i = 0; i < ZOOM_STEPS.length; i++) {
            if (Math.abs(ZOOM_STEPS[i] - zoom) < 1e-6) {
                idx = i;
                break;
            }
        }
        idx = Math.max(0, Math.min(ZOOM_STEPS.length - 1, idx + dir));
        zoom = ZOOM_STEPS[idx];
        for (PagePanel p : pagePanels) {
            p.setZoom(zoom);
        }
        statusLabel.setText("Zoom: " + Math.round(zoom * 100) + "%");
    }

    private void repaintPages() {
        for (PagePanel p : pagePanels) {
            p.repaint();
        }
    }

    private void closeDocument() {
        if (document != null) {
            try {
                document.close();
            } catch (Exception ignored) {
                // best effort
            }
            document = null;
        }
    }

    private void error(String title, Exception ex) {
        ex.printStackTrace();
        JOptionPane.showMessageDialog(this,
                title + ":\n" + ex.getMessage(),
                "Error", JOptionPane.ERROR_MESSAGE);
        statusLabel.setText(title + ": " + ex.getMessage());
    }

    // ------------------------------------------------------------------- main

    public static void main(String[] args) {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
            // default L&F is fine
        }
        SwingUtilities.invokeLater(() -> {
            PdfEditorApp app = new PdfEditorApp();
            app.setVisible(true);
            if (args.length > 0) {
                File f = new File(args[0]);
                if (f.exists()) {
                    app.openPdf(f);
                }
            }
        });
    }
}
