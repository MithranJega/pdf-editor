package com.pdfeditor;

import java.awt.*;
import java.awt.geom.Rectangle2D;

/**
 * A single edit applied to a PDF page.
 *
 * <p>The rectangle is stored in <b>render-pixel</b> coordinates (top-left origin) at the
 * fixed {@link PagePanel#RENDER_DPI}. This keeps the box independent of the current zoom
 * level; the exporter converts it to PDF user-space points when saving.</p>
 */
public class EditBox {

    private final int pageIndex;

    /** Rectangle in render-pixel coordinates (top-left origin, at RENDER_DPI). */
    private Rectangle2D.Double rect;

    /** Replacement text drawn on top of the covered region. */
    private String text = "";

    /** Font size in points. 0 (or negative) means auto-fit to the box height. */
    private float fontSize = 0f;

    /** Colour of the drawn text. */
    private Color textColor = Color.BLACK;

    /** Colour that covers the original content ("eraser" colour). */
    private Color fillColor = Color.WHITE;

    /** Horizontal alignment of the text inside the box. */
    public enum Align { LEFT, CENTER, RIGHT }
    private Align align = Align.LEFT;

    /** Font family selection (generic category used for the UI dropdown / fallback). */
    public enum FontFamily { HELVETICA, TIMES, COURIER }
    private FontFamily fontFamily = FontFamily.HELVETICA;

    /**
     * Exact original font family detected under the selection (e.g. "Calibri"), so the export
     * can reproduce it precisely. {@code null} means "use the generic {@link #fontFamily}", e.g.
     * for user-typed text or when the user overrides the font manually.
     */
    private String fontName = null;

    private boolean bold = false;

    /**
     * Exact baseline / left edge (render-pixel space) of the original text under the selection,
     * captured at detection time. When present, the exporter anchors the replacement to these
     * so it lands pixel-for-pixel where the original sat (no baseline approximation). {@code NaN}
     * means "not detected" (e.g. a user-created empty box) → fall back to box-centred placement.
     */
    private double originBaselineYpx = Double.NaN;
    private double originLeftPx = Double.NaN;
    private double originRightPx = Double.NaN;

    public EditBox(int pageIndex, Rectangle2D.Double rect) {
        this.pageIndex = pageIndex;
        this.rect = rect;
    }

    /** Deep copy, used for undo/redo snapshots. */
    public EditBox(EditBox other) {
        this.pageIndex = other.pageIndex;
        this.rect = new Rectangle2D.Double(
                other.rect.x, other.rect.y, other.rect.width, other.rect.height);
        this.text = other.text;
        this.fontSize = other.fontSize;
        this.textColor = other.textColor;
        this.fillColor = other.fillColor;
        this.align = other.align;
        this.fontFamily = other.fontFamily;
        this.fontName = other.fontName;
        this.bold = other.bold;
        this.originBaselineYpx = other.originBaselineYpx;
        this.originLeftPx = other.originLeftPx;
        this.originRightPx = other.originRightPx;
    }

    public int getPageIndex() { return pageIndex; }

    public Rectangle2D.Double getRect() { return rect; }
    public void setRect(Rectangle2D.Double rect) { this.rect = rect; }

    public String getText() { return text; }
    public void setText(String text) { this.text = text == null ? "" : text; }

    public float getFontSize() { return fontSize; }
    public void setFontSize(float fontSize) { this.fontSize = fontSize; }
    public boolean isAutoFont() { return fontSize <= 0f; }

    public Color getTextColor() { return textColor; }
    public void setTextColor(Color textColor) { this.textColor = textColor; }

    public Color getFillColor() { return fillColor; }
    public void setFillColor(Color fillColor) { this.fillColor = fillColor; }

    public Align getAlign() { return align; }
    public void setAlign(Align align) { this.align = align; }

    public FontFamily getFontFamily() { return fontFamily; }
    public void setFontFamily(FontFamily fontFamily) { this.fontFamily = fontFamily; }

    public String getFontName() { return fontName; }
    public void setFontName(String fontName) { this.fontName = fontName; }

    public boolean isBold() { return bold; }
    public void setBold(boolean bold) { this.bold = bold; }

    public double getOriginBaselineYpx() { return originBaselineYpx; }
    public void setOriginBaselineYpx(double v) { this.originBaselineYpx = v; }

    public double getOriginLeftPx() { return originLeftPx; }
    public void setOriginLeftPx(double v) { this.originLeftPx = v; }

    public double getOriginRightPx() { return originRightPx; }
    public void setOriginRightPx(double v) { this.originRightPx = v; }

    public double getOriginCenterXpx() { return (originLeftPx + originRightPx) / 2.0; }

    /** True when the original baseline/left were captured (detected text, not a blank box). */
    public boolean hasOrigin() { return !Double.isNaN(originBaselineYpx); }

    @Override
    public String toString() {
        String label = text.isEmpty() ? "(empty)" : text;
        if (label.length() > 28) {
            label = label.substring(0, 27) + "…";
        }
        return "p" + (pageIndex + 1) + ": " + label;
    }
}
