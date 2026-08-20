package com.pdfeditor;

import java.awt.Color;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Detects the text/font/size/colours underneath a selection, so an {@link EditBox} can be
 * pre-filled to match the existing content (Sejda-style "click text and edit it").
 *
 * <p>Pure logic with no Swing dependency, so it can be unit-tested headlessly. All coordinates
 * are render-pixel space (top-left origin) at {@link PagePanel#RENDER_DPI}.</p>
 */
public class BoxDetector {

    private final List<TextExtractor.Glyph> glyphs;
    private final List<BufferedImage> pageImages;

    public BoxDetector(List<TextExtractor.Glyph> glyphs, List<BufferedImage> pageImages) {
        this.glyphs = glyphs;
        this.pageImages = pageImages;
    }

    /** Bounding box of the contiguous text run under a click, or {@code null} if none is near. */
    public Rectangle2D.Double textRunRect(int page, double px, double py) {
        List<TextExtractor.Glyph> line = new ArrayList<>();
        for (TextExtractor.Glyph g : glyphs) {
            if (g.page == page && py >= g.yTopPx - 2 && py <= g.yTopPx + g.heightPx + 2) {
                line.add(g);
            }
        }
        if (line.isEmpty()) {
            TextExtractor.Glyph nearest = null;
            double best = Double.MAX_VALUE;
            for (TextExtractor.Glyph g : glyphs) {
                if (g.page != page) {
                    continue;
                }
                double d = Math.abs(g.centerY() - py);
                if (d < best) {
                    best = d;
                    nearest = g;
                }
            }
            if (nearest == null || best > nearest.heightPx * 0.9) {
                return null;
            }
            double band = nearest.heightPx * 0.7;
            for (TextExtractor.Glyph g : glyphs) {
                if (g.page == page && Math.abs(g.centerY() - nearest.centerY()) <= band) {
                    line.add(g);
                }
            }
        }

        line.sort(Comparator.comparingDouble(g -> g.xLeftPx));
        double h = medianHeight(line);
        double gapThresh = Math.max(18, h * 1.2);

        int seed = 0;
        double bestDx = Double.MAX_VALUE;
        for (int i = 0; i < line.size(); i++) {
            TextExtractor.Glyph g = line.get(i);
            double right = g.xLeftPx + g.widthPx;
            double dx = px < g.xLeftPx ? g.xLeftPx - px : (px > right ? px - right : 0);
            if (dx < bestDx) {
                bestDx = dx;
                seed = i;
            }
        }

        int lo = seed;
        while (lo > 0) {
            TextExtractor.Glyph prev = line.get(lo - 1);
            TextExtractor.Glyph cur = line.get(lo);
            if (cur.xLeftPx - (prev.xLeftPx + prev.widthPx) > gapThresh) {
                break;
            }
            lo--;
        }
        int hi = seed;
        while (hi < line.size() - 1) {
            TextExtractor.Glyph cur = line.get(hi);
            TextExtractor.Glyph next = line.get(hi + 1);
            if (next.xLeftPx - (cur.xLeftPx + cur.widthPx) > gapThresh) {
                break;
            }
            hi++;
        }

        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -1, maxY = -1;
        for (int i = lo; i <= hi; i++) {
            TextExtractor.Glyph g = line.get(i);
            minX = Math.min(minX, g.xLeftPx);
            minY = Math.min(minY, g.yTopPx);
            maxX = Math.max(maxX, g.xLeftPx + g.widthPx);
            maxY = Math.max(maxY, g.yTopPx + g.heightPx);
        }
        // Slightly asymmetric padding: keep the left edge tight (so left-aligned replacement text
        // lines up with the original) while covering glyph/anti-alias overhang on the right.
        minX -= 3; maxX += 6; minY -= 3; maxY += 3;

        BufferedImage img = pageImages.get(page);
        minX = Math.max(0, minX);
        minY = Math.max(0, minY);
        maxX = Math.min(img.getWidth(), maxX);
        maxY = Math.min(img.getHeight(), maxY);
        return new Rectangle2D.Double(minX, minY, maxX - minX, maxY - minY);
    }

    /** Fill an edit box's text/font/size/colours from the glyphs (and pixels) it covers. */
    public void detectAndApply(EditBox box) {
        List<TextExtractor.Glyph> inside = glyphsInside(box.getPageIndex(), box.getRect());
        if (!inside.isEmpty()) {
            List<Double> sizes = new ArrayList<>();
            for (TextExtractor.Glyph g : inside) {
                sizes.add(g.sizePt);
            }
            float size = Math.round(median(sizes) * 2f) / 2f; // nearest 0.5 pt
            box.setFontSize(size);                             // explicit size -> auto-fit off
            box.setFontFamily(majorityFamily(inside));
            box.setFontName(majorityFontName(inside));         // exact original font, e.g. "Calibri"
            box.setBold(majorityBold(inside));
            box.setText(assembleText(inside));

            // Anchor the replacement to the original text's exact baseline & left edge so it
            // lands in the same place (no baseline approximation on export).
            List<Double> baselines = new ArrayList<>();
            double minLeft = Double.MAX_VALUE;
            double maxRight = -Double.MAX_VALUE;
            for (TextExtractor.Glyph g : inside) {
                baselines.add(g.yTopPx + g.heightPx); // getYDirAdj (baseline) in pixels
                minLeft = Math.min(minLeft, g.xLeftPx);
                maxRight = Math.max(maxRight, g.xLeftPx + g.widthPx);
            }
            box.setOriginBaselineYpx(median(baselines));
            box.setOriginRightPx(maxRight);

            // Left-align the replacement to the COLUMN's left edge, not the original text's own
            // left edge. IRCTC left-aligns cell values (e.g. Booking/Current Status) under their
            // column header, but a short original value (e.g. "RAC/18") is rendered indented, so
            // anchoring to its own left would keep the edited text indented. Instead we anchor to
            // the header directly above the value (falling back to the value's own left when no
            // header is found), so the replacement starts under the header like a real ticket.
            double colLeft = columnLeftPx(box.getPageIndex(), inside, minLeft, maxRight);
            box.setOriginLeftPx(Double.isNaN(colLeft) ? minLeft : Math.min(minLeft, colLeft));
            box.setAlign(EditBox.Align.LEFT);
        }

        BufferedImage img = box.getPageIndex() < pageImages.size()
                ? pageImages.get(box.getPageIndex()) : null;
        if (img != null) {
            Color bg = sampleBackground(img, box.getRect());
            box.setFillColor(bg);
            if (!inside.isEmpty()) {
                box.setTextColor(sampleTextColor(img, box.getRect(), bg));
            }
        }
    }

    /**
     * Find the left edge of the column a value sits in, by locating the header text on the line
     * directly above it that horizontally overlaps the value. Returns the leftmost glyph x of that
     * header line, or {@code NaN} if no header is found above (e.g. the value is not in a table).
     */
    private double columnLeftPx(int page, List<TextExtractor.Glyph> cluster,
                                double minLeft, double maxRight) {
        if (cluster.isEmpty()) {
            return Double.NaN;
        }
        double avgH = 0, midY = 0;
        for (TextExtractor.Glyph g : cluster) {
            avgH += g.heightPx;
            midY += g.yTopPx + g.heightPx / 2.0;
        }
        avgH /= cluster.size();
        midY /= cluster.size();

        // Find the closest text line above the value that horizontally overlaps its span (the
        // column header). Allow a generous vertical gap: a table header row typically sits ~2.5
        // line-heights above the value row.
        double nearestAboveY = Double.NaN;
        for (TextExtractor.Glyph g : glyphs) {
            if (g.page != page) continue;
            double gy = g.yTopPx + g.heightPx / 2.0;
            double above = midY - gy;
            if (above < avgH * 0.6 || above > avgH * 3.5) continue;      // must be a line above
            double gRight = g.xLeftPx + g.widthPx;
            if (gRight <= minLeft || g.xLeftPx >= maxRight) continue;     // must overlap the column
            if (Double.isNaN(nearestAboveY) || gy > nearestAboveY) {
                nearestAboveY = gy;                                       // closest line above
            }
        }
        if (Double.isNaN(nearestAboveY)) {
            return Double.NaN;
        }

        // Grab the whole header run the value sits under (not just the glyphs that overlap a short
        // value) so a short value is anchored to the header's true left edge, not its middle.
        double valueCenterX = (minLeft + maxRight) / 2.0;
        Rectangle2D.Double header = textRunRect(page, valueCenterX, nearestAboveY);
        return header == null ? Double.NaN : header.x;
    }

    private List<TextExtractor.Glyph> glyphsInside(int page, Rectangle2D.Double r) {
        List<TextExtractor.Glyph> in = new ArrayList<>();
        for (TextExtractor.Glyph g : glyphs) {
            if (g.page == page && r.contains(g.centerX(), g.centerY())) {
                in.add(g);
            }
        }
        return in;
    }

    String assembleText(List<TextExtractor.Glyph> in) {
        List<TextExtractor.Glyph> sorted = new ArrayList<>(in);
        sorted.sort((a, b) -> {
            if (Math.abs(a.yTopPx - b.yTopPx) > Math.max(a.heightPx, b.heightPx) * 0.6) {
                return Double.compare(a.yTopPx, b.yTopPx);
            }
            return Double.compare(a.xLeftPx, b.xLeftPx);
        });
        double avgW = 0;
        for (TextExtractor.Glyph g : sorted) {
            avgW += g.widthPx;
        }
        avgW = sorted.isEmpty() ? 1 : avgW / sorted.size();

        StringBuilder sb = new StringBuilder();
        TextExtractor.Glyph prev = null;
        for (TextExtractor.Glyph g : sorted) {
            if (prev != null) {
                if (g.yTopPx - prev.yTopPx > Math.max(prev.heightPx, g.heightPx) * 0.6) {
                    sb.append('\n');
                } else if (g.xLeftPx - (prev.xLeftPx + prev.widthPx) > avgW * 0.28) {
                    sb.append(' ');
                }
            }
            sb.append(g.unicode);
            prev = g;
        }
        return sb.toString().trim();
    }

    private EditBox.FontFamily majorityFamily(List<TextExtractor.Glyph> in) {
        int times = 0, courier = 0, sans = 0;
        for (TextExtractor.Glyph g : in) {
            String n = g.fontName.toLowerCase();
            if (n.contains("times") || n.contains("serif") || n.contains("roman")
                    || n.contains("georgia") || n.contains("minion") || n.contains("garamond")) {
                times++;
            } else if (n.contains("courier") || n.contains("mono") || n.contains("consol")) {
                courier++;
            } else {
                sans++;
            }
        }
        if (times >= sans && times >= courier) {
            return EditBox.FontFamily.TIMES;
        }
        if (courier >= sans && courier >= times) {
            return EditBox.FontFamily.COURIER;
        }
        return EditBox.FontFamily.HELVETICA;
    }

    /** Most common original font among the glyphs, cleaned to a family name (e.g. "Calibri"). */
    private String majorityFontName(List<TextExtractor.Glyph> in) {
        Map<String, Integer> counts = new HashMap<>();
        String best = null;
        int bestCount = 0;
        for (TextExtractor.Glyph g : in) {
            String fam = cleanFontName(g.fontName);
            if (fam.isEmpty()) {
                continue;
            }
            int c = counts.merge(fam, 1, Integer::sum);
            if (c > bestCount) {
                bestCount = c;
                best = fam;
            }
        }
        return best;
    }

    /** Strip a PDF subset prefix ("ABCDEF+") and style suffixes to get a plain family name. */
    static String cleanFontName(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replaceAll("^[A-Z]{6}\\+", "");   // subset tag
        int dash = s.indexOf('-');
        if (dash > 0) {
            s = s.substring(0, dash);                    // "Arial-BoldMT" -> "Arial"
        }
        // Drop common PostScript/style suffixes left on the family token.
        s = s.replaceAll("(?i)(PSMT|PS|MT|BoldItalic|Bold|Italic|Oblique|Regular)$", "");
        return s.trim();
    }

    private boolean majorityBold(List<TextExtractor.Glyph> in) {
        int bold = 0;
        for (TextExtractor.Glyph g : in) {
            if (g.bold) {
                bold++;
            }
        }
        return bold * 2 >= in.size();
    }

    private double median(List<Double> values) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Double> v = new ArrayList<>(values);
        Collections.sort(v);
        return v.get(v.size() / 2);
    }

    private double medianHeight(List<TextExtractor.Glyph> in) {
        List<Double> hs = new ArrayList<>();
        for (TextExtractor.Glyph g : in) {
            hs.add(g.heightPx);
        }
        return Math.max(1, median(hs));
    }

    private Color sampleBackground(BufferedImage img, Rectangle2D.Double r) {
        int x0 = clampInt((int) r.x, 0, img.getWidth() - 1);
        int y0 = clampInt((int) r.y, 0, img.getHeight() - 1);
        int x1 = clampInt((int) (r.x + r.width), 1, img.getWidth());
        int y1 = clampInt((int) (r.y + r.height), 1, img.getHeight());

        // Pass 1: histogram of coarse colour buckets to find the dominant (background) bucket.
        Map<Integer, Integer> counts = new HashMap<>();
        int bestBucket = 0, bestCount = -1;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                int q = quantize(img.getRGB(x, y));
                int c = counts.merge(q, 1, Integer::sum);
                if (c > bestCount) {
                    bestCount = c;
                    bestBucket = q;
                }
            }
        }

        // Pass 2: average the ACTUAL pixels in that bucket, so pure white stays 255 (not 248).
        long sr = 0, sg = 0, sb = 0, n = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                int rgb = img.getRGB(x, y);
                if (quantize(rgb) == bestBucket) {
                    sr += (rgb >> 16) & 0xFF;
                    sg += (rgb >> 8) & 0xFF;
                    sb += rgb & 0xFF;
                    n++;
                }
            }
        }
        if (n == 0) {
            return Color.WHITE;
        }
        return new Color((int) (sr / n), (int) (sg / n), (int) (sb / n));
    }

    /**
     * Estimate the true ink colour of the text, ignoring anti-aliasing. At small sizes no pixel
     * is fully covered, so both the background halo and even the stroke interiors are lightened
     * toward the background — averaging any of them yields a colour that is too light, so the
     * redrawn text looks faded. We instead take the <b>purest</b> pixels (those furthest from the
     * background), which are closest to the real fill colour, and average just those.
     */
    private Color sampleTextColor(BufferedImage img, Rectangle2D.Double r, Color bg) {
        int x0 = clampInt((int) r.x, 0, img.getWidth() - 1);
        int y0 = clampInt((int) r.y, 0, img.getHeight() - 1);
        int x1 = clampInt((int) (r.x + r.width), 1, img.getWidth());
        int y1 = clampInt((int) (r.y + r.height), 1, img.getHeight());

        // Pass 1: find the maximum distance-from-background (the purest ink present).
        int maxDist = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                maxDist = Math.max(maxDist, dist(img.getRGB(x, y), bg));
            }
        }
        if (maxDist < 40) {
            return Color.BLACK; // no real ink found
        }

        // Pass 2: average only the purest pixels (>= 88% of the max distance), then extrapolate
        // that colour along the background->ink line to full coverage to undo residual blending.
        int threshold = (int) (maxDist * 0.88);
        double sr = 0, sg = 0, sb = 0;
        long n = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                int rgb = img.getRGB(x, y);
                if (dist(rgb, bg) >= threshold) {
                    sr += (rgb >> 16) & 0xFF;
                    sg += (rgb >> 8) & 0xFF;
                    sb += rgb & 0xFF;
                    n++;
                }
            }
        }
        if (n == 0) {
            return Color.BLACK;
        }
        double pr = sr / n, pg = sg / n, pb = sb / n;

        // Extrapolate toward full coverage. Grey (black) text is usually thin and low-coverage,
        // so its purest pixels are still lightened and need a firm push toward the true fill
        // (typically solid black). Chromatic text (e.g. a blue heading) is larger/higher-coverage,
        // so its purest pixels already sit close to the true colour — push little, or the hue
        // over-saturates.
        double chroma = Math.max(pr, Math.max(pg, pb)) - Math.min(pr, Math.min(pg, pb));
        double k = chroma < 30 ? 1.25 : 1.1;
        int rr = clampInt((int) Math.round(bg.getRed() + (pr - bg.getRed()) * k), 0, 255);
        int gg = clampInt((int) Math.round(bg.getGreen() + (pg - bg.getGreen()) * k), 0, 255);
        int bb = clampInt((int) Math.round(bg.getBlue() + (pb - bg.getBlue()) * k), 0, 255);
        return new Color(rr, gg, bb);
    }

    private static int dist(int rgb, Color bg) {
        return Math.abs(((rgb >> 16) & 0xFF) - bg.getRed())
                + Math.abs(((rgb >> 8) & 0xFF) - bg.getGreen())
                + Math.abs((rgb & 0xFF) - bg.getBlue());
    }

    private static int quantize(int rgb) {
        int r = (rgb >> 16) & 0xF8;
        int g = (rgb >> 8) & 0xF8;
        int b = rgb & 0xF8;
        return (r << 16) | (g << 8) | b;
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
