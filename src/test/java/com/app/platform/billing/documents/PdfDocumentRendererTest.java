package com.app.platform.billing.documents;

import com.app.platform.billing.documents.DocumentModels.Amounts;
import com.app.platform.billing.documents.DocumentModels.DocumentView;
import com.app.platform.billing.documents.DocumentModels.LineItem;
import com.app.platform.billing.documents.DocumentModels.PlanView;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** billing.md 10.4 / AC4: the layout, golden text, determinism and the absence of every active PDF feature. */
class PdfDocumentRendererTest {

    private final PdfDocumentRenderer renderer = new PdfDocumentRenderer(new com.app.config.brand.BrandProperties("Brandtest"));
    private static final Instant ISSUED = Instant.parse("2026-12-11T09:30:07Z");

    static Map<String, String> fullBusiness() {
        Map<String, String> b = new LinkedHashMap<>();
        b.put("name", "Example Business Ltd");
        b.put("address", "1 Example Street, Accra");
        b.put("tin", "C0000000000");
        b.put("email", "billing@business.example");
        b.put("phone", "+233200000000");
        b.put("footer", "Thank you for your business.");
        return b;
    }

    static Map<String, Object> member() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("shopName", "Kente Cosmetics");
        m.put("ownerName", "Ama Mensah");
        m.put("ownerEmail", "ama@kente.example");
        m.put("billingAddress", "12 Example Road, Kumasi");
        return m;
    }

    static DocumentView doc(String type, String number, Map<String, String> business, Map<String, Object> member, Amounts amounts, String description) {
        long unit = amounts.netPesewas();
        return new DocumentView(501, type, number, ISSUED, "GHS", "sub-l-12-tc-0-1", 9001L, type.equals("CREDIT_NOTE") ? 7001L : null,
                type.equals("CREDIT_NOTE") ? 501L : null, type.equals("CREDIT_NOTE") ? "CREDITED" : "PAID", Instant.parse("2026-12-11T09:30:00Z"),
                Instant.parse("2027-01-11T09:30:00Z"), new PlanView("GROWTH", "Growth", "MONTHLY"),
                List.of(new LineItem(description, 1, unit, unit)), amounts, business, member);
    }

    static Amounts plain(long total) {
        return new Amounts(total, 0, total, null, null, null);
    }

    private String text(byte[] pdf) throws Exception {
        try (PDDocument d = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(d);
        }
    }

    private String flat(byte[] pdf) throws Exception {
        return text(pdf).replaceAll("\\s+", " ");
    }

    @Test
    void anInvoice_showsItsTitleNumberDatePeriodReferenceTotalAndStatus() throws Exception {
        byte[] pdf = renderer.render(doc("INVOICE", "SUB-2026-000001", Map.of(), Map.of("shopName", "Acme Widgets", "ownerEmail", "owner@acme.example"),
                plain(39900), "Growth plan, monthly, 11 Dec 2026 to 11 Jan 2027"));
        String t = flat(pdf);
        assertThat(t).contains("INVOICE").contains("No. SUB-2026-000001").contains("Date: 11 Dec 2026").contains("Status: PAID")
                .contains("Period: 11 Dec 2026 to 11 Jan 2027").contains("Payment reference: sub-l-12-tc-0-1")
                .contains("Growth plan, monthly, 11 Dec 2026 to 11 Jan 2027").contains("GHS 399.00").contains("Total")
                .contains("Acme Widgets").contains("owner@acme.example").contains("Plan: Growth (monthly)");
        assertThat(t).doesNotContain("RECEIPT").doesNotContain("CREDIT NOTE");
        assertThat(new String(pdf, 0, 8, java.nio.charset.StandardCharsets.ISO_8859_1)).startsWith("%PDF-");
    }

    @Test
    void aReceiptIsVisiblyDifferent_itsTitleSaysReceipt_andItShowsPAID() throws Exception {
        String t = flat(renderer.render(doc("RECEIPT", "REC-2026-000001", Map.of(), Map.of("shopName", "Acme Widgets", "ownerEmail", "owner@acme.example"),
                plain(39900), "Growth plan")));
        assertThat(t).contains("RECEIPT").contains("No. REC-2026-000001").contains("PAID. Payment of GHS 399.00 received").contains("Total paid");
        assertThat(t).doesNotContain("INVOICE").doesNotContain("CREDIT NOTE");
    }

    @Test
    void aCreditNote_hasNegativeAmounts_itsOwnTitle_andNoPaidStatus() throws Exception {
        Amounts a = new Amounts(-8696, -1304, -10000, 1500, true, "VAT");
        String t = flat(renderer.render(doc("CREDIT_NOTE", "CN-2026-000001", Map.of(), Map.of("shopName", "Acme", "ownerEmail", "o@acme.example"), a,
                "Refund of part of invoice SUB-2026-000001")));
        assertThat(t).contains("CREDIT NOTE").contains("No. CN-2026-000001").contains("Status: CREDITED").contains("-GHS 100.00").contains("-GHS 86.96")
                .contains("-GHS 13.04").contains("Total credited").contains("VAT (15%, included)").contains("Refund of part of invoice SUB-2026-000001");
        assertThat(t).doesNotContain("PAID").doesNotContain("RECEIPT");
    }

    @Test
    void emptyBusinessIdentity_isAbsent_noBlankLabelAndNoTinLine() throws Exception {
        String t = flat(renderer.render(doc("INVOICE", "SUB-2026-000001", Map.of(), member(), plain(39900), "Growth plan")));
        assertThat(t).doesNotContain("TIN").doesNotContain("Example Business").doesNotContain("null").doesNotContain("Tax").doesNotContain("VAT");
        // only the lines of the existing settings
        Map<String, String> onlyName = new LinkedHashMap<>();
        onlyName.put("name", "Only Name Ltd");
        String t2 = flat(renderer.render(doc("INVOICE", "SUB-2026-000001", onlyName, member(), plain(39900), "Growth plan")));
        assertThat(t2).contains("Only Name Ltd").doesNotContain("TIN:").doesNotContain("Thank you");
    }

    @Test
    void aFullIdentityAndATaxLine_arePrinted() throws Exception {
        Amounts a = new Amounts(34696, 5204, 39900, 1500, true, "VAT");
        String t = flat(renderer.render(doc("INVOICE", "SUB-2027-000014", fullBusiness(), member(), a, "Growth plan, monthly, 3 Feb 2027 to 3 Mar 2027")));
        assertThat(t).contains("Example Business Ltd").contains("1 Example Street, Accra").contains("TIN: C0000000000").contains("billing@business.example")
                .contains("+233200000000").contains("Thank you for your business.").contains("Subtotal (excluding tax)").contains("GHS 346.96")
                .contains("VAT (15%, included)").contains("GHS 52.04").contains("GHS 399.00").contains("Ama Mensah").contains("12 Example Road, Kumasi");
        Amounts exclusive = new Amounts(39900, 5985, 45885, 1500, false, "VAT");
        String t2 = flat(renderer.render(doc("INVOICE", "SUB-2027-000015", Map.of(), member(), exclusive, "x")));
        assertThat(t2).contains("VAT (15%, added)").contains("GHS 458.85").contains("Subtotal");
        Amounts fractional = new Amounts(100, 1, 101, 125, true, "");
        assertThat(flat(renderer.render(doc("INVOICE", "SUB-1", Map.of(), member(), fractional, "x")))).contains("Tax (1.25%, included)");
    }

    @Test
    void aRedactedMemberBlock_printsNoPersonalData() throws Exception {
        String t = flat(renderer.render(doc("INVOICE", "SUB-2026-000001", fullBusiness(), Map.of("redacted", true), plain(39900), "Growth plan")));
        assertThat(t).contains("Personal data redacted").doesNotContain("Kente").doesNotContain("Ama Mensah").doesNotContain("ama@kente.example")
                .doesNotContain("Kumasi");
        assertThat(t).contains("Example Business Ltd").contains("SUB-2026-000001").contains("GHS 399.00"); // the issuer's records are unaffected
    }

    @Test
    void hostileText_isOnlyEverPlainGlyphs_noMarkupNoControlCharactersNoLongWordOverflowNoUnsupportedGlyphCrash() throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("shopName", "<script>alert(1)</script> & \"Shop\" \u202Egnirts\u202C \u0000\u0007 end");
        m.put("ownerName", "Emoji 😀 and 中文 name");
        m.put("ownerEmail", "a".repeat(300) + "@x.example");
        m.put("billingAddress", "line1\nline2\r\n" + "W".repeat(500));
        Map<String, String> b = new LinkedHashMap<>();
        b.put("name", "${7*7} {{7*7}} %s %n <b>bold</b> $1 \\1");
        b.put("footer", "(" + "f".repeat(1000) + ")");
        byte[] pdf = renderer.render(doc("INVOICE", "../../000007", b, m, plain(39900), "<img src=x onerror=alert(1)> " + "L".repeat(400)));
        String t = flat(pdf);
        assertThat(t).contains("<script>alert(1)</script>").contains("${7*7} {{7*7}} %s %n <b>bold</b> $1 \\1").contains("No. ../../000007");
        assertThat(t).doesNotContain("\u202E").doesNotContain("\u0000").doesNotContain("\u0007");
        assertThat(t).contains("Emoji ? and ?? name"); // glyphs the embedded font lacks become '?', nothing throws
        assertThat(pdf.length).isLessThan(200_000);
    }

    @Test
    void theBytesAreDeterministic_sameDocumentSameBytes_evenAcrossTime() throws Exception {
        DocumentView d = doc("INVOICE", "SUB-2026-000001", fullBusiness(), member(), new Amounts(34696, 5204, 39900, 1500, true, "VAT"), "Growth plan");
        byte[] a = renderer.render(d);
        Thread.sleep(1100);
        byte[] b = new PdfDocumentRenderer(new com.app.config.brand.BrandProperties("Brandtest")).render(d);
        assertThat(b).isEqualTo(a);
        // a different document is different bytes
        assertThat(renderer.render(doc("RECEIPT", "REC-2026-000001", fullBusiness(), member(), plain(39900), "Growth plan"))).isNotEqualTo(a);
    }

    @Test
    void theMetadata_isTheIssueInstant_notTheRenderTime_andCarriesNoPersonalData() throws Exception {
        byte[] pdf = renderer.render(doc("INVOICE", "SUB-2026-000001", fullBusiness(), member(), plain(39900), "Growth plan"));
        try (PDDocument d = Loader.loadPDF(pdf)) {
            var info = d.getDocumentInformation();
            assertThat(info.getCreationDate().toInstant()).isEqualTo(ISSUED);
            assertThat(info.getModificationDate().toInstant()).isEqualTo(ISSUED);
            assertThat(info.getTitle()).isEqualTo("INVOICE SUB-2026-000001");
            assertThat(info.getProducer()).isEqualTo("Brandtest billing");
            assertThat(info.getAuthor()).isNull();
            assertThat(info.getKeywords()).isNull();
            assertThat(info.getSubject()).isNull();
            assertThat(d.getNumberOfPages()).isEqualTo(1);
        }
    }

    @Test
    void everyFontIsEmbedded_andNoActiveContentExists() throws Exception {
        byte[] pdf = renderer.render(doc("INVOICE", "SUB-2026-000001", fullBusiness(), member(), plain(39900), "Growth plan"));
        try (PDDocument d = Loader.loadPDF(pdf)) {
            int fonts = 0;
            for (PDPage page : d.getPages()) {
                for (COSName n : page.getResources().getFontNames()) {
                    PDFont f = page.getResources().getFont(n);
                    assertThat(f.isEmbedded()).as("font " + f.getName() + " is embedded").isTrue();
                    fonts++;
                }
            }
            assertThat(fonts).isGreaterThanOrEqualTo(1);
            Set<String> forbidden = Set.of("JS", "JavaScript", "URI", "Launch", "OpenAction", "AA", "AcroForm", "XFA", "EmbeddedFile", "EmbeddedFiles",
                    "Names", "Annots", "RichMedia", "GoToR", "SubmitForm", "ImportData", "Movie", "Sound", "Metadata");
            java.util.Set<COSBase> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            java.util.List<String> hits = new java.util.ArrayList<>();
            walk(d.getDocument().getTrailer(), forbidden, seen, hits);
            assertThat(hits).as("forbidden PDF keys").isEmpty();
            assertThat(d.getDocumentCatalog().getAcroForm()).isNull();
            assertThat(d.getDocumentCatalog().getOpenAction()).isNull();
            assertThat(d.getPage(0).getAnnotations()).isEmpty();
        }
    }

    private static void walk(COSBase b, Set<String> forbidden, Set<COSBase> seen, List<String> hits) {
        if (b == null || !seen.add(b)) {
            return;
        }
        if (b instanceof COSObject o) {
            walk(o.getObject(), forbidden, seen, hits);
        } else if (b instanceof COSDictionary dict) {
            for (COSName k : dict.keySet()) {
                if (forbidden.contains(k.getName())) {
                    hits.add(k.getName());
                }
                walk(dict.getItem(k), forbidden, seen, hits);
            }
        } else if (b instanceof org.apache.pdfbox.cos.COSArray arr) {
            for (COSBase e : arr) {
                walk(e, forbidden, seen, hits);
            }
        }
    }

    @Test
    void theRenderIsMemoryBounded_manyConcurrentRendersAllSucceed_withAtMostFourInFlight() throws Exception {
        DocumentView d = doc("INVOICE", "SUB-2026-000001", fullBusiness(), member(), plain(39900), "Growth plan");
        byte[] expected = renderer.render(d);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(16);
        try {
            List<java.util.concurrent.Future<byte[]>> fs = new java.util.ArrayList<>();
            for (int i = 0; i < 40; i++) {
                fs.add(pool.submit(() -> renderer.render(d)));
            }
            for (var f : fs) {
                assertThat(f.get(60, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(expected);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(PdfDocumentRenderer.MAX_CONCURRENT).isEqualTo(4);
    }

    @Test
    void moneyFormatting_atTheBounds() {
        assertThat(PdfDocumentRenderer.money(0)).isEqualTo("GHS 0.00");
        assertThat(PdfDocumentRenderer.money(5)).isEqualTo("GHS 0.05");
        assertThat(PdfDocumentRenderer.money(100)).isEqualTo("GHS 1.00");
        assertThat(PdfDocumentRenderer.money(123456789)).isEqualTo("GHS 1,234,567.89");
        assertThat(PdfDocumentRenderer.money(-10000)).isEqualTo("-GHS 100.00");
        assertThat(PdfDocumentRenderer.percent(1500)).isEqualTo("15");
        assertThat(PdfDocumentRenderer.percent(250)).isEqualTo("2.5");
        assertThat(PdfDocumentRenderer.percent(5)).isEqualTo("0.05");
    }
}
