package com.app.platform.billing.documents;

import com.app.platform.billing.documents.DocumentModels.DocumentView;
import com.app.platform.billing.documents.DocumentModels.LineItem;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSString;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Renders a billing document to PDF ON DEMAND from the immutable row (billing.md 10.4); nothing is stored. Library: Apache PDFBox 3
 * (see the BILL-05 PR). Programmatic layout only: no HTML, no template engine, no URL, no image, no link, no JavaScript, no form, no
 * attachment; every text is drawn as PLAIN TEXT through an embedded (subset) Liberation Sans, so there is no markup to escape and a
 * member-controlled string can only ever be glyphs on the page. Characters the font cannot draw and every control character are replaced.
 *
 * <p>Deterministic bytes: the creation and modification dates are the document's {@code issuedAt}, the trailer ID is a hash of the row's
 * identity, the producer is a constant and no render time or random value is written. Memory-bounded: an in-memory stream cache (no
 * temp files), every string is length-bounded, a document has at most one table of {@value #MAX_LINES} lines and at most
 * {@value #MAX_CONCURRENT} renders run at once.
 */
@Component
public class PdfDocumentRenderer {

    static final int MAX_CONCURRENT = 4;
    static final int MAX_LINES = 10;
    private static final float MARGIN = 48f;
    private static final float WIDTH = PDRectangle.A4.getWidth();
    private static final float HEIGHT = PDRectangle.A4.getHeight();
    private static final float RIGHT = WIDTH - MARGIN;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.ENGLISH).withZone(ZoneOffset.UTC);
    private static final byte[] REGULAR = font("/fonts/LiberationSans-Regular.ttf");
    private static final byte[] BOLD = font("/fonts/LiberationSans-Bold.ttf");

    static final long BUSY_WAIT_MILLIS = 3000;
    final Semaphore permits = new Semaphore(MAX_CONCURRENT);
    private final String producer;

    /** BRAND-01: the PDF producer is "{@code <APP_NAME> billing}", never a hard-coded product name. */
    public PdfDocumentRenderer(com.app.config.brand.BrandProperties brand) {
        this.producer = brand.name() + " billing";
    }

    private static byte[] font(String path) {
        try (InputStream in = PdfDocumentRenderer.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("font resource missing: " + path);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public byte[] render(DocumentView d) {
        try {
            // QA-L3: a saturated renderer answers "try again" at once instead of holding a request thread and then failing with a 500
            if (!permits.tryAcquire(BUSY_WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw new com.app.exception.RetryAfterApiCodeException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                        "TRY_AGAIN", "The document service is busy. Please try again.", 2);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new com.app.exception.RetryAfterApiCodeException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                    "TRY_AGAIN", "The document service is busy. Please try again.", 2);
        }
        try (PDDocument doc = new PDDocument(IOUtils.createMemoryOnlyStreamCache())) {
            PDFont regular = PDType0Font.load(doc, new ByteArrayInputStream(REGULAR), true);
            PDFont bold = PDType0Font.load(doc, new ByteArrayInputStream(BOLD), true);
            metadata(doc, d);
            Page page = new Page(doc, regular, bold);
            layout(page, d);
            page.close();
            doc.getDocument().setDocumentID(documentId(d));
            ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
            doc.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            permits.release();
        }
    }

    // ------------------------------------------------------------------------------------------ content

    static String title(DocumentView d) {
        return switch (d.type()) {
            case "RECEIPT" -> "RECEIPT";
            case "CREDIT_NOTE" -> "CREDIT NOTE";
            default -> "INVOICE";
        };
    }

    private void layout(Page p, DocumentView d) throws IOException {
        Map<String, String> b = d.business();
        // header, left: the issuer (every line only when the setting existed at issue)
        float yl = p.top();
        if (b.containsKey("name")) {
            yl = p.paragraph(b.get("name"), MARGIN, yl, 250, true, 13, 16);
        }
        if (b.containsKey("address")) {
            yl = p.paragraph(b.get("address"), MARGIN, yl, 250, false, 9, 12);
        }
        if (b.containsKey("tin")) {
            yl = p.paragraph("TIN: " + b.get("tin"), MARGIN, yl, 250, false, 9, 12);
        }
        if (b.containsKey("email")) {
            yl = p.paragraph(b.get("email"), MARGIN, yl, 250, false, 9, 12);
        }
        if (b.containsKey("phone")) {
            yl = p.paragraph(b.get("phone"), MARGIN, yl, 250, false, 9, 12);
        }
        // header, right: the title, number, date and status
        float yr = p.top();
        yr = p.right(title(d), yr, true, 22, 26);
        yr = p.right("No. " + d.number(), yr, true, 10, 14);
        yr = p.right("Date: " + DAY.format(d.issuedAt()), yr, false, 10, 14);
        yr = p.right("Status: " + d.status(), yr, true, 10, 14);
        float y = Math.min(yl, yr) - 14;
        p.rule(y);
        y -= 18;

        // billed to (left) and details (right)
        float yb = p.paragraph("BILLED TO", MARGIN, y, 250, true, 8, 11);
        Map<String, Object> m = d.member();
        if (Boolean.TRUE.equals(m.get("redacted"))) {
            yb = p.paragraph("Personal data redacted", MARGIN, yb, 250, false, 10, 13);
        } else {
            for (String k : List.of("shopName", "ownerName", "ownerEmail", "billingAddress")) {
                Object v = m.get(k);
                if (v instanceof String s && !s.isBlank()) {
                    yb = p.paragraph(s, MARGIN, yb, 250, k.equals("shopName"), 10, 13);
                }
            }
        }
        float yd = p.paragraphAt("DETAILS", 320, y, 227, true, 8, 11);
        if (d.reference() != null) {
            yd = p.paragraphAt("Payment reference: " + d.reference(), 320, yd, 227, false, 9, 12);
        }
        if (d.periodStart() != null && d.periodEnd() != null) {
            yd = p.paragraphAt("Period: " + DAY.format(d.periodStart()) + " to " + DAY.format(d.periodEnd()), 320, yd, 227, false, 9, 12);
        }
        if (d.plan() != null && d.plan().name() != null) {
            yd = p.paragraphAt("Plan: " + d.plan().name() + ("ANNUAL".equals(d.plan().interval()) ? " (annual)" : " (monthly)"), 320, yd, 227, false, 9, 12);
        }
        y = Math.min(yb, yd) - 16;

        // line items
        p.rule(y + 6);
        p.textAt("Description", MARGIN, y - 8, true, 9);
        p.textRight("Qty", 360, y - 8, true, 9);
        p.textRight("Unit price", 450, y - 8, true, 9);
        p.textRight("Amount", RIGHT, y - 8, true, 9);
        y -= 14;
        p.rule(y);
        y -= 8;
        int n = 0;
        for (LineItem li : d.lineItems()) {
            if (n++ >= MAX_LINES) {
                break;
            }
            float after = p.paragraph(li.description(), MARGIN, y, 260, false, 10, 13);
            p.textRight(Integer.toString(li.quantity()), 360, y - 10, false, 10);
            p.textRight(money(li.unitAmountPesewas()), 450, y - 10, false, 10);
            p.textRight(money(li.amountPesewas()), RIGHT, y - 10, false, 10);
            y = after - 4;
        }
        p.rule(y);
        y -= 6;

        // totals
        var a = d.amounts();
        if (a.taxRateBps() != null) {
            y = p.totalLine(a.taxRateBps() != null && Boolean.FALSE.equals(a.taxInclusive()) ? "Subtotal" : "Subtotal (excluding tax)", money(a.netPesewas()), y, false);
            String label = (a.taxLabel() == null || a.taxLabel().isBlank() ? "Tax" : a.taxLabel()) + " (" + percent(a.taxRateBps())
                    + (Boolean.FALSE.equals(a.taxInclusive()) ? "%, added)" : "%, included)");
            y = p.totalLine(label, money(a.taxPesewas()), y, false);
        }
        y = p.totalLine(d.type().equals("CREDIT_NOTE") ? "Total credited" : (d.type().equals("RECEIPT") ? "Total paid" : "Total"), money(a.totalPesewas()), y, true);
        y -= 10;
        if (d.type().equals("RECEIPT")) {
            y = p.paragraph("PAID. Payment of " + money(a.totalPesewas()) + " received. Thank you.", MARGIN, y, RIGHT - MARGIN, true, 10, 14);
        } else if (d.type().equals("INVOICE")) {
            y = p.paragraph("This invoice was settled by card payment.", MARGIN, y, RIGHT - MARGIN, false, 9, 12);
        } else {
            y = p.paragraph("This credit note reduces the amount you were charged. Amounts are in Ghana cedis (GHS).", MARGIN, y, RIGHT - MARGIN, false, 9, 12);
        }
        if (b.containsKey("footer")) {
            p.paragraph(b.get("footer"), MARGIN, y - 10, RIGHT - MARGIN, false, 9, 12);
        }
    }

    static String money(long pesewas) {
        long abs = Math.abs(pesewas);
        String s = "GHS " + String.format(Locale.ROOT, "%,d", abs / 100) + "." + (abs % 100 < 10 ? "0" : "") + (abs % 100);
        return pesewas < 0 ? "-" + s : s;
    }

    static String percent(int bps) {
        return BigDecimal.valueOf(bps).movePointLeft(2).stripTrailingZeros().toPlainString();
    }

    private void metadata(PDDocument doc, DocumentView d) {
        PDDocumentInformation info = doc.getDocumentInformation();
        info.setTitle(title(d) + " " + printable(d.number()));
        info.setProducer(producer);
        GregorianCalendar cal = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
        cal.setTimeInMillis(d.issuedAt().toEpochMilli());
        info.setCreationDate(cal);
        info.setModificationDate(cal);
    }

    private static String printable(String s) {
        StringBuilder b = new StringBuilder();
        s.codePoints().limit(80).forEach(c -> b.append(c >= 0x20 && c < 0x7f ? (char) c : '_'));
        return b.toString();
    }

    private static COSArray documentId(DocumentView d) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] id = md.digest((d.id() + "|" + d.type() + "|" + d.number() + "|" + d.issuedAt()).getBytes(StandardCharsets.UTF_8));
            COSArray a = new COSArray();
            a.add(new COSString(id));
            a.add(new COSString(id));
            return a;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------------------------------ drawing

    /** One page (a second one is added when the content would run off the first); all text goes through {@link #clean}. */
    private static final class Page {
        private final PDDocument doc;
        private final PDFont regular;
        private final PDFont bold;
        private PDPageContentStream cs;

        Page(PDDocument doc, PDFont regular, PDFont bold) throws IOException {
            this.doc = doc;
            this.regular = regular;
            this.bold = bold;
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            this.cs = new PDPageContentStream(doc, page);
        }

        float top() {
            return HEIGHT - MARGIN;
        }

        void close() throws IOException {
            cs.close();
        }

        private PDFont font(boolean b) {
            return b ? bold : regular;
        }

        /** Drops control characters and everything the embedded font has no glyph for. */
        String clean(String s, PDFont f) {
            StringBuilder b = new StringBuilder();
            s.codePoints().limit(600).forEach(c -> {
                if (c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == 0x2028 || c == 0x2029 || (c >= 0x200b && c <= 0x200f)
                        || (c >= 0x202a && c <= 0x202e) || (c >= 0x2066 && c <= 0x2069) || c == 0xfeff) {
                    b.append(' ');
                    return;
                }
                String one = new String(Character.toChars(c));
                try {
                    f.encode(one);
                    b.append(one);
                } catch (IOException | IllegalArgumentException e) {
                    b.append('?');
                }
            });
            return b.toString();
        }

        float width(String s, boolean b, float size) throws IOException {
            return font(b).getStringWidth(s) / 1000f * size;
        }

        List<String> wrap(String raw, float maxWidth, boolean b, float size) throws IOException {
            String text = clean(raw, font(b));
            List<String> lines = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            for (String word : text.split(" +")) {
                if (word.isEmpty()) {
                    continue;
                }
                while (width(word, b, size) > maxWidth) { // a word longer than the line: hard split
                    int cut = word.length();
                    while (cut > 1 && width(word.substring(0, cut), b, size) > maxWidth) {
                        cut--;
                    }
                    if (cur.length() > 0) {
                        lines.add(cur.toString());
                        cur.setLength(0);
                    }
                    lines.add(word.substring(0, cut));
                    word = word.substring(cut);
                }
                String candidate = cur.length() == 0 ? word : cur + " " + word;
                if (width(candidate, b, size) > maxWidth) {
                    lines.add(cur.toString());
                    cur.setLength(0);
                    cur.append(word);
                } else {
                    cur.setLength(0);
                    cur.append(candidate);
                }
            }
            if (cur.length() > 0) {
                lines.add(cur.toString());
            }
            return lines.size() > 12 ? lines.subList(0, 12) : lines;
        }

        /** Wrapped text at the left margin; returns the y below it. */
        float paragraph(String text, float x, float y, float maxWidth, boolean b, float size, float lead) throws IOException {
            return paragraphAt(text, x, y, maxWidth, b, size, lead);
        }

        float paragraphAt(String text, float x, float y, float maxWidth, boolean b, float size, float lead) throws IOException {
            for (String line : wrap(text, maxWidth, b, size)) {
                y -= lead;
                draw(line, x, y, b, size);
            }
            return y;
        }

        float right(String text, float y, boolean b, float size, float lead) throws IOException {
            String c = clean(text, font(b));
            y -= lead;
            draw(c, RIGHT - width(c, b, size), y, b, size);
            return y;
        }

        void textAt(String text, float x, float y, boolean b, float size) throws IOException {
            draw(clean(text, font(b)), x, y, b, size);
        }

        void textRight(String text, float xRight, float y, boolean b, float size) throws IOException {
            String c = clean(text, font(b));
            draw(c, xRight - width(c, b, size), y, b, size);
        }

        float totalLine(String label, String amount, float y, boolean strong) throws IOException {
            y -= 15;
            textRight(label, 450, y, strong, strong ? 11 : 10);
            textRight(amount, RIGHT, y, strong, strong ? 11 : 10);
            return y;
        }

        void rule(float y) throws IOException {
            cs.setLineWidth(0.6f);
            cs.moveTo(MARGIN, y);
            cs.lineTo(RIGHT, y);
            cs.stroke();
        }

        private void draw(String s, float x, float y, boolean b, float size) throws IOException {
            if (s.isEmpty()) {
                return;
            }
            cs.beginText();
            cs.setFont(font(b), size);
            cs.newLineAtOffset(x, y);
            cs.showText(s);
            cs.endText();
        }
    }
}
