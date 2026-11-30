package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.platform.billing.settings.NumberFormats;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** billing.md 10.4, 21 item 29: a number format is operator-typed data, so the file name is reduced to {@code A-Za-z0-9._-}. */
class DocumentFileNamesTest {

    @Test
    void anOrdinaryNumberIsKept() {
        assertThat(DocumentFileNames.pdfName("SUB-2026-000001")).isEqualTo("SUB-2026-000001.pdf");
        assertThat(DocumentFileNames.contentDisposition("SUB-2026-000001")).isEqualTo("attachment; filename=\"SUB-2026-000001.pdf\"");
    }

    @Test
    void hostileButValidFormats_neverYieldAPathSeparatorADotDotOrAQuote() {
        assertThat(NumberFormats.isValid("../../{YYYY}-{NNNNNN}")).as("the premise: this format is VALID by 4.1").isTrue();
        assertThat(NumberFormats.isValid("{NNNNNN}{NNNNNN}{YYYY}")).isTrue();
        List<String> formats = List.of("../../{YYYY}{NNNNNN}", "{NNNNNN}{NNNNNN}{YYYY}", "{YYYY}{YYYY}/{NNNNNN}", "a/b\\c.{NNNNNN}.{YYYY}", "..{NNNNNN}..",
                ".hidden-{NNNNNN}", "x{NNNNNN}.", "{YYYY}/../{NNNNNN}", "%2e%2e/{NNNNNN}");
        for (String f : formats) {
            String number = NumberFormats.render(f, 2026, 7);
            String name = DocumentFileNames.pdfName(number);
            assertThat(name).as(number).matches("[A-Za-z0-9._-]+").doesNotContain("..", "/", "\\", "\"", "%");
            assertThat(name).doesNotStartWith(".");
            assertThat(DocumentFileNames.contentDisposition(number)).as(number).matches("attachment; filename=\"[A-Za-z0-9._-]+\"");
        }
    }

    @Test
    void theExactReductions() {
        assertThat(DocumentFileNames.sanitise("../../000007")).isEqualTo("____000007");
        assertThat(DocumentFileNames.sanitise("..")).isEqualTo("_");
        assertThat(DocumentFileNames.sanitise(".hidden")).isEqualTo("_hidden");
        assertThat(DocumentFileNames.sanitise("a b\r\n\"c\"")).isEqualTo("a_b___c_");
        assertThat(DocumentFileNames.sanitise("")).isEqualTo("document");
        assertThat(DocumentFileNames.sanitise(null)).isEqualTo("document");
        assertThat(DocumentFileNames.sanitise("x".repeat(500))).hasSize(DocumentFileNames.MAX_BASE);
    }

    @Test
    void aControlCharacterOrHeaderInjectionInANumberCannotEndUpInTheHeader() {
        String name = DocumentFileNames.contentDisposition("SUB-1\r\nSet-Cookie: x=1");
        assertThat(name).startsWith("attachment; filename=\"").endsWith(".pdf\"");
        String value = name.substring("attachment; filename=\"".length());
        assertThat(value).doesNotContain("\r", "\n", ":", " ", ";");
    }
}
