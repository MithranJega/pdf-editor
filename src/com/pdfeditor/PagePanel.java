package com.pdfeditor;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.List;

/**
 * Displays one rendered PDF page and lets the user drag out selection rectangles.
 *
 * <p>The page is rendered once at {@link #RENDER_DPI} into a {@link BufferedImage}. The panel
 * paints that image scaled by the current zoom factor, so selection maths is done in
 * render-pixel space (zoom-independent) and only scaled for display.</p>
 */
public class PagePanel extends JPanel {

    /** DPI used to rasterise the page. 150 gives a crisp editing surface. */
    public static final float RENDER_DPI = 150f;
    /** Points-per-pixel factor at RENDER_DPI (points = pixels / RENDER_SCALE). */
    public static final double RENDER_SCALE = RENDER_DPI / 72.0;

    private final PdfEditorApp app;
    private final int pageIndex;
    private final BufferedImage pageImage;
    private final List<EditBox> boxes;

    private double zoom = 1.0;

    // In-progress drag (render-pixel coordinates).
    private Rectangle2D.Double dragRect;

    public PagePanel(PdfEditorApp app, int pageIndex, BufferedImage pageImage, List<EditBox> boxes) {
        this.app = app;
        this.pageIndex = pageIndex;
        this.pageImage = pageImage;
        this.boxes = boxes;
        setBackground(new Color(120, 120, 120));
        setCursor(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));

        MouseAdapter mouse = new MouseAdapter() {
            private double startX, startY;

            @Override
            public void mousePressed(MouseEvent e) {
                double px = e.getX() / zoom;
                double py = e.getY() / zoom;

                // Select an existing box if clicked inside one.
                EditBox hit = boxAt(px, py);
                if (hit != null) {
                    app.selectBox(hit);
                    dragRect = null;
                    return;
                }
                startX = px;
                startY = py;
                dragRect = new Rectangle2D.Double(px, py, 0, 0);
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                if (dragRect == null) {
                    return;
                }
                double px = clamp(e.getX() / zoom, 0, pageImage.getWidth());
                double py = clamp(e.getY() / zoom, 0, pageImage.getHeight());
                dragRect.x = Math.min(startX, px);
                dragRect.y = Math.min(startY, py);
                dragRect.width = Math.abs(px - startX);
                dragRect.height = Math.abs(py - startY);
                repaint();
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                if (dragRect == null) {
                    return;
                }
                Rectangle2D.Double r = dragRect;
                dragRect = null;
                if (r.width < 5 && r.height < 5) {
                    // A click (no meaningful drag): snap to the text under the cursor.
                    app.createBoxFromClick(pageIndex, startX, startY);
                } else {
                    // A dragged region: use it as-is, auto-detecting any text inside.
                    app.createBoxFromDrag(pageIndex, r);
                }
                repaint();
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private EditBox boxAt(double px, double py) {
        // Iterate in reverse so the topmost (most recently added) box wins.
        for (int i = boxes.size() - 1; i >= 0; i--) {
            EditBox b = boxes.get(i);
            if (b.getPageIndex() == pageIndex && b.getRect().contains(px, py)) {
                return b;
            }
        }
        return null;
    }

    public void setZoom(double zoom) {
        this.zoom = zoom;
        revalidate();
        repaint();
    }

    @Override
    public Dimension getPreferredSize() {
        return new Dimension(
                (int) Math.round(pageImage.getWidth() * zoom),
                (int) Math.round(pageImage.getHeight() * zoom));
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON);

        int w = (int) Math.round(pageImage.getWidth() * zoom);
        int h = (int) Math.round(pageImage.getHeight() * zoom);
        g2.drawImage(pageImage, 0, 0, w, h, null);

        EditBox selected = app.getSelectedBox();
        for (EditBox b : boxes) {
            if (b.getPageIndex() != pageIndex) {
                continue;
            }
            drawBox(g2, b, b == selected);
        }

        if (dragRect != null) {
            g2.setColor(new Color(0, 120, 215));
            g2.setStroke(new BasicStroke(1.5f));
            g2.draw(scaled(dragRect));
        }
        g2.dispose();
    }

    private void drawBox(Graphics2D g2, EditBox b, boolean selected) {
        Rectangle r = scaled(b.getRect());

        // Semi-transparent fill to show the "cover" area during editing.
        Color f = b.getFillColor();
        g2.setColor(new Color(f.getRed(), f.getGreen(), f.getBlue(), 235));
        g2.fill(r);

        // Preview the replacement text roughly where it will land.
        if (!b.getText().isEmpty()) {
            drawPreviewText(g2, b, r);
        }

        g2.setStroke(new BasicStroke(selected ? 2f : 1f));
        g2.setColor(selected ? new Color(0, 120, 215) : new Color(220, 60, 60));
        g2.draw(r);
    }

    private void drawPreviewText(Graphics2D g2, EditBox b, Rectangle r) {
        float sizePt = b.isAutoFont()
                ? (float) (b.getRect().height / RENDER_SCALE) * 0.72f
                : b.getFontSize();
        // Convert points to on-screen pixels: points -> render px -> zoomed px.
        int pxSize = Math.max(6, (int) Math.round(sizePt * RENDER_SCALE * zoom));
        int style = b.isBold() ? java.awt.Font.BOLD : java.awt.Font.PLAIN;
        String family;
        switch (b.getFontFamily()) {
            case TIMES: family = "Serif"; break;
            case COURIER: family = "Monospaced"; break;
            default: family = "SansSerif"; break;
        }
        g2.setFont(new java.awt.Font(family, style, pxSize));
        g2.setColor(b.getTextColor());
        java.awt.FontMetrics fm = g2.getFontMetrics();
        int textW = fm.stringWidth(b.getText());
        int tx;
        switch (b.getAlign()) {
            case CENTER: tx = r.x + (r.width - textW) / 2; break;
            case RIGHT: tx = r.x + r.width - textW - 2; break;
            default: tx = r.x + 2; break;
        }
        int baseline = r.y + r.height - (int) Math.round(r.height * 0.22);
        g2.drawString(b.getText(), tx, baseline);
    }

    private Rectangle scaled(Rectangle2D.Double r) {
        return new Rectangle(
                (int) Math.round(r.x * zoom),
                (int) Math.round(r.y * zoom),
                (int) Math.round(r.width * zoom),
                (int) Math.round(r.height * zoom));
    }
}
