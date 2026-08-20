package com.pdfeditor;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.util.Matrix;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Applies a list of {@link EditBox} edits onto a {@link PDDocument} and saves the result.
 *
 * <p>Each edit is rendered by (1) covering the selected region with a filled rectangle
 * ("eraser") and (2) drawing the replacement text on top. Coordinates arrive in render-pixel
 * space (top-left origin, at {@link PagePanel#RENDER_DPI}) and are converted to PDF user space.</p>
 */
public class PdfExporter {

    private static final double SC = 1.0 / PagePanel.RENDER_SCALE; // pixels -> points

    /** Cache of embedded Unicode fonts, keyed by family+bold, per export run. */
    private final Map<String, PDFont> fontCache = new HashMap<>();

    public void export(PDDocument doc, List<EditBox> boxes, File out) throws Exception {
        // Group edits by page so we open one content stream per page.
        for (int pageIndex = 0; pageIndex < doc.getNumberOfPages(); pageIndex++) {
            PDPage page = doc.getPage(pageIndex);
            int rotation = normalizeRotation(page.getRotation());
            if (rotation != 0 && rotation != 180) {
                throw new UnsupportedOperationException(
                        "Page " + (pageIndex + 1) + " is rotated " + rotation
                                + "\u00B0. Only 0\u00B0/180\u00B0 pages are supported.");
            }

            final int pi = pageIndex;
            boolean hasEdits = boxes.stream().anyMatch(b -> b.getPageIndex() == pi);
            if (!hasEdits) {
                continue;
            }

            try (PDPageContentStream cs = new PDPageContentStream(
                    doc, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                for (EditBox b : boxes) {
                    if (b.getPageIndex() == pageIndex) {
                        applyEdit(doc, page, cs, b, rotation);
                    }
                }
            }
        }
        doc.save(out);
    }

    private void applyEdit(PDDocument doc, PDPage page, PDPageContentStream cs,
                           EditBox b, int rotation) throws Exception {
        PDRectangle crop = page.getCropBox();
        double llx = crop.getLowerLeftX();
        double lly = crop.getLowerLeftY();
        double urx = crop.getUpperRightX();
        double ury = crop.getUpperRightY();

        double rx = b.getRect().x;
        double ry = b.getRect().y;
        double rw = b.getRect().width;
        double rh = b.getRect().height;

        // Box edges in points (image space, top-left origin).
        double leftPt = rx * SC;
        double topPt = ry * SC;
        double widthPt = rw * SC;
        double heightPt = rh * SC;

        // 1) Cover rectangle (axis-aligned for rotation 0/180).
        double ux;
        double uy;
        if (rotation == 0) {
            ux = llx + leftPt;
            uy = ury - topPt - heightPt;
        } else { // 180
            ux = urx - leftPt - widthPt;
            uy = lly + topPt;
        }
        cs.setNonStrokingColor(b.getFillColor());
        cs.addRect((float) ux, (float) uy, (float) widthPt, (float) heightPt);
        cs.fill();

        if (b.getText().isEmpty()) {
            return;
        }

        // 2) Replacement text.
        PDFont font = resolveFont(doc, b);
        String text = font instanceof PDType1Font ? sanitizeForStandardFont(b.getText()) : b.getText();

        float fontSize = b.isAutoFont()
                ? (float) (heightPt * 0.72)
                : b.getFontSize();

        // Auto-shrink to fit the box width (only in auto mode, so explicit sizes are respected).
        double textWidthPt = safeStringWidth(font, text) / 1000.0 * fontSize;
        if (b.isAutoFont() && textWidthPt > widthPt * 0.98 && textWidthPt > 0) {
            fontSize *= (float) (widthPt * 0.98 / textWidthPt);
            textWidthPt = safeStringWidth(font, text) / 1000.0 * fontSize;
        }

        // Baseline position in image-space points (top-left origin).
        // Default: approximate by vertically centring the text in the box (used for blank boxes).
        double topPad = Math.max(0, (heightPt - fontSize) / 2.0);
        double ascent = fontSize * 0.78;
        double baseImgYFromTop = topPt + topPad + ascent;

        double leftAlignPt;
        switch (b.getAlign()) {
            case CENTER: leftAlignPt = leftPt + (widthPt - textWidthPt) / 2.0; break;
            case RIGHT: leftAlignPt = leftPt + widthPt - textWidthPt - 1.5; break;
            default: leftAlignPt = leftPt + 1.5; break;
        }

        // Preferred: anchor to the ORIGINAL text's exact baseline & edge, so the replacement
        // lands where the original text sat (matches size, height and position).
        if (b.hasOrigin()) {
            baseImgYFromTop = b.getOriginBaselineYpx() * SC;
            switch (b.getAlign()) {
                case LEFT:
                    leftAlignPt = b.getOriginLeftPx() * SC;
                    break;
                case CENTER:
                    // Center the replacement around the original text's true midpoint, not the
                    // padded box center. This keeps shorter/longer replacements visually centered
                    // at exactly the same column position as the original.
                    leftAlignPt = b.getOriginCenterXpx() * SC - textWidthPt / 2.0;
                    break;
                case RIGHT:
                    leftAlignPt = b.getOriginRightPx() * SC - textWidthPt;
                    break;
                default:
                    break;
            }
        }

        double tx;
        double ty;
        float angle;
        if (rotation == 0) {
            tx = llx + leftAlignPt;
            ty = ury - baseImgYFromTop;
            angle = 0f;
        } else { // 180
            tx = urx - leftAlignPt;
            ty = lly + baseImgYFromTop;
            angle = (float) Math.PI;
        }

        cs.beginText();
        cs.setFont(font, fontSize);
        cs.setNonStrokingColor(b.getTextColor());
        cs.setTextMatrix(Matrix.getRotateInstance(angle, (float) tx, (float) ty));
        cs.showText(text);
        cs.endText();
    }

    private float safeStringWidth(PDFont font, String text) {
        try {
            return font.getStringWidth(text);
        } catch (Exception e) {
            return text.length() * 500f; // rough fallback
        }
    }

    private PDFont resolveFont(PDDocument doc, EditBox b) {
        String key = (b.getFontName() != null ? b.getFontName() : b.getFontFamily().name())
                + (b.isBold() ? "-bold" : "");
        PDFont cached = fontCache.get(key);
        if (cached != null) {
            return cached;
        }

        PDFont font = null;
        // 1) Exact original font (e.g. "Calibri") so the edit is visually indistinguishable.
        if (b.getFontName() != null) {
            font = loadSystemFontByName(doc, b.getFontName(), b.isBold());
        }
        // 2) Generic family -> Arial/Times/Courier.
        if (font == null) {
            font = loadSystemFont(doc, b.getFontFamily(), b.isBold());
        }
        // 3) Built-in standard font (last resort; loses exact shape but never fails).
        if (font == null) {
            font = standardFont(b.getFontFamily(), b.isBold());
        }
        fontCache.put(key, font);
        return font;
    }

    /**
     * Find and embed the Windows font file matching an exact family name (e.g. "Calibri",
     * "Times New Roman"), preferring the bold variant when requested.
     */
    private PDFont loadSystemFontByName(PDDocument doc, String family, boolean bold) {
        String norm = family.replaceAll("[^A-Za-z]", "").toLowerCase();
        if (norm.isEmpty()) {
            return null;
        }
        // Curated base file names for families whose file names don't match the family text.
        Map<String, String[]> curated = new HashMap<>();
        curated.put("timesnewroman", new String[] {"times", "timesbd"});
        curated.put("couriernew", new String[] {"cour", "courbd"});
        curated.put("arialnarrow", new String[] {"arialn", "arialnb"});
        curated.put("segoeui", new String[] {"segoeui", "segoeuib"});
        curated.put("cambria", new String[] {"cambria", "cambriab"});

        List<String> bases = new ArrayList<>();
        if (curated.containsKey(norm)) {
            String[] c = curated.get(norm);
            bases.add(bold ? c[1] : c[0]);
            bases.add(c[0]); // fall back to regular if the bold file is missing
        }
        // Generic guesses: many Windows files are just "<family>.ttf" / "<family>b(d).ttf".
        if (bold) {
            bases.add(norm + "bd");
            bases.add(norm + "b");
            bases.add(norm + "bold");
        }
        bases.add(norm);

        String dir = fontsDir();
        for (String base : bases) {
            for (String ext : new String[] {".ttf", ".otf"}) {
                File f = new File(dir + base + ext);
                if (f.exists()) {
                    try {
                        return PDType0Font.load(doc, f);
                    } catch (Exception ignored) {
                        // try the next candidate
                    }
                }
            }
        }
        return null;
    }

    private String fontsDir() {
        String winFonts = System.getenv("WINDIR");
        if (winFonts == null) {
            winFonts = "C:\\Windows";
        }
        return winFonts + File.separator + "Fonts" + File.separator;
    }

    /** Load a Unicode-capable TrueType font from the Windows font folder (embeds a subset). */
    private PDFont loadSystemFont(PDDocument doc, EditBox.FontFamily family, boolean bold) {
        String winFonts = System.getenv("WINDIR");
        if (winFonts == null) {
            winFonts = "C:\\Windows";
        }
        String dir = winFonts + File.separator + "Fonts" + File.separator;

        String[] candidates;
        switch (family) {
            case TIMES:
                candidates = bold ? new String[] {"timesbd.ttf"} : new String[] {"times.ttf"};
                break;
            case COURIER:
                candidates = bold ? new String[] {"courbd.ttf"} : new String[] {"cour.ttf"};
                break;
            default: // HELVETICA -> Arial (broad Unicode incl. the rupee sign)
                candidates = bold
                        ? new String[] {"arialbd.ttf", "segoeuib.ttf"}
                        : new String[] {"arial.ttf", "segoeui.ttf"};
                break;
        }
        for (String name : candidates) {
            File f = new File(dir + name);
            if (f.exists()) {
                try {
                    return PDType0Font.load(doc, f);
                } catch (Exception ignored) {
                    // Try the next candidate.
                }
            }
        }
        return null;
    }

    private PDFont standardFont(EditBox.FontFamily family, boolean bold) {
        switch (family) {
            case TIMES:
                return bold ? PDType1Font.TIMES_BOLD : PDType1Font.TIMES_ROMAN;
            case COURIER:
                return bold ? PDType1Font.COURIER_BOLD : PDType1Font.COURIER;
            default:
                return bold ? PDType1Font.HELVETICA_BOLD : PDType1Font.HELVETICA;
        }
    }

    /** Replace characters the standard 14 fonts cannot encode (WinAnsi) so showText never throws. */
    private String sanitizeForStandardFont(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\u20B9') {          // ₹ rupee sign -> "Rs."
                sb.append("Rs.");
            } else if (c <= 0x7E || (c >= 0xA0 && c <= 0xFF)) {
                sb.append(c);             // ASCII + Latin-1 supplement are safe in WinAnsi
            } else {
                sb.append('?');
            }
        }
        return sb.toString();
    }

    private int normalizeRotation(int rotation) {
        int r = rotation % 360;
        if (r < 0) {
            r += 360;
        }
        return r;
    }
}
