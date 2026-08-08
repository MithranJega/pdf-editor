package com.pdfeditor;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.TextPosition;

import java.util.ArrayList;
import java.util.List;

/**
 * Extracts every glyph of a PDF with its position, font and size, so the editor can detect
 * the font/size of the text underneath a selection box.
 *
 * <p>All coordinates are stored in <b>render-pixel</b> space (top-left origin, at
 * {@link PagePanel#RENDER_DPI}) to match {@link EditBox} rectangles directly.</p>
 */
public class TextExtractor {

    /** One character with its render-pixel bounding box and font metadata. */
    public static class Glyph {
        public final int page;
        public final double xLeftPx;
        public final double yTopPx;
        public final double widthPx;
        public final double heightPx;
        public final double sizePt;
        public final String fontName;
        public final boolean bold;
        public final String unicode;

        Glyph(int page, double xLeftPx, double yTopPx, double widthPx, double heightPx,
              double sizePt, String fontName, boolean bold, String unicode) {
            this.page = page;
            this.xLeftPx = xLeftPx;
            this.yTopPx = yTopPx;
            this.widthPx = widthPx;
            this.heightPx = heightPx;
            this.sizePt = sizePt;
            this.fontName = fontName;
            this.bold = bold;
            this.unicode = unicode;
        }

        public double centerX() { return xLeftPx + widthPx / 2.0; }
        public double centerY() { return yTopPx + heightPx / 2.0; }
    }

    /** Extract glyphs for every page. */
    public List<Glyph> extract(PDDocument document) throws Exception {
        List<Glyph> glyphs = new ArrayList<>();
        for (int i = 0; i < document.getNumberOfPages(); i++) {
            final int pageIndex = i;
            PDFTextStripper stripper = new PDFTextStripper() {
                @Override
                protected void writeString(String string, List<TextPosition> positions) {
                    for (TextPosition tp : positions) {
                        String u = tp.getUnicode();
                        if (u == null || u.trim().isEmpty()) {
                            continue;
                        }
                        double sc = PagePanel.RENDER_SCALE;
                        double h = tp.getHeightDir();
                        // getYDirAdj() is the glyph baseline measured from the top of the page;
                        // subtract the height to get the top edge.
                        double xLeft = tp.getXDirAdj() * sc;
                        double yTop = (tp.getYDirAdj() - h) * sc;
                        double w = tp.getWidthDirAdj() * sc;

                        String fontName = tp.getFont() != null && tp.getFont().getName() != null
                                ? tp.getFont().getName() : "";
                        boolean bold = isBold(tp, fontName);

                        glyphs.add(new Glyph(pageIndex, xLeft, yTop, w, h * sc,
                                tp.getFontSizeInPt(), fontName, bold, u));
                    }
                }
            };
            stripper.setStartPage(i + 1);
            stripper.setEndPage(i + 1);
            stripper.setSortByPosition(true);
            stripper.getText(document); // triggers writeString; return value unused
        }
        return glyphs;
    }

    private static boolean isBold(TextPosition tp, String fontName) {
        String lower = fontName.toLowerCase();
        if (lower.contains("bold") || lower.contains("black") || lower.contains("heavy")
                || lower.contains("semibold")) {
            return true;
        }
        try {
            if (tp.getFont() != null && tp.getFont().getFontDescriptor() != null) {
                return tp.getFont().getFontDescriptor().isForceBold()
                        || tp.getFont().getFontDescriptor().getFontWeight() >= 600;
            }
        } catch (Exception ignored) {
            // fall through
        }
        return false;
    }
}
