package com.app.catalog;

import com.app.exception.ApiCodeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** BARCODE-01: the canonical barcode form (write) and the lookup key (read). Pure unit test, no Spring. */
class ProductBarcodeTest {

    private static ApiCodeException invalid(String raw) {
        try {
            ProductBarcode.normalise(raw);
        } catch (ApiCodeException e) {
            return e;
        }
        throw new AssertionError("expected 400 BARCODE_INVALID for [" + raw + "]");
    }

    @Test
    void nullAndBlankMeanNoBarcode() {
        assertThat(ProductBarcode.normalise(null)).isNull();
        assertThat(ProductBarcode.normalise("")).isNull();
        assertThat(ProductBarcode.normalise("   \t\n ")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"96385074", "4006381333931", "5901234123457", "10012345678902", "0012345678905"})
    void validGs1CodesAreKeptAsDigits(String code) {
        assertThat(ProductBarcode.normalise(code)).isEqualTo(code);
    }

    @Test
    void upcA12IsStoredAsEan13WithALeadingZero() {
        assertThat(ProductBarcode.normalise("012345678905")).isEqualTo("0012345678905");
        assertThat(ProductBarcode.normalise("036000291452")).isEqualTo("0036000291452");
        // the UPC-A and its EAN-13 spelling are the same code
        assertThat(ProductBarcode.normalise("036000291452")).isEqualTo(ProductBarcode.normalise("0036000291452"));
    }

    @Test
    void surroundingWhitespaceIsTrimmed() {
        assertThat(ProductBarcode.normalise("  4006381333931 \t")).isEqualTo("4006381333931");
        assertThat(ProductBarcode.normalise("\n012345678905\r\n")).isEqualTo("0012345678905");
        assertThat(ProductBarcode.normalise("  AB-12 ")).isEqualTo("AB-12");
    }

    @ParameterizedTest
    @ValueSource(strings = {"96385075", "4006381333932", "012345678906", "10012345678903", "5901234123450"})
    void aWrongCheckDigitIs400(String code) {
        ApiCodeException e = invalid(code);
        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(e.getCode()).isEqualTo("BARCODE_INVALID");
        assertThat(e.getMessage()).isEqualTo(ProductBarcode.CHECK_DIGIT_WRONG);
    }

    @Test
    void otherCodesAreKeptAsTyped_caseAndInnerSpacesIncluded() {
        assertThat(ProductBarcode.normalise("Ab-12/x")).isEqualTo("Ab-12/x");
        assertThat(ProductBarcode.normalise("CODE 39")).isEqualTo("CODE 39");
        assertThat(ProductBarcode.normalise("1")).isEqualTo("1");
        // digits of a length GS1 does not use are a plain code, no check digit
        assertThat(ProductBarcode.normalise("123456")).isEqualTo("123456");
        assertThat(ProductBarcode.normalise("123456789")).isEqualTo("123456789");
        assertThat(ProductBarcode.normalise("123456789012345")).isEqualTo("123456789012345");
        assertThat(ProductBarcode.normalise("!~")).isEqualTo("!~");
    }

    @Test
    void textCodesCompareCaseInsensitively_viaTheMatchKey() {
        assertThat(ProductBarcode.matchKey(ProductBarcode.normalise("ab-12")))
                .isEqualTo(ProductBarcode.matchKey(ProductBarcode.normalise("AB-12")));
        assertThat(ProductBarcode.matchKey(null)).isNull();
    }

    @Test
    void lengthLimitIs64() {
        assertThat(ProductBarcode.normalise("A".repeat(64))).hasSize(64);
        assertThat(ProductBarcode.normalise("  " + "A".repeat(64) + "  ")).hasSize(64);
        ApiCodeException e = invalid("A".repeat(65));
        assertThat(e.getCode()).isEqualTo("BARCODE_INVALID");
        assertThat(e.getMessage()).isEqualTo(ProductBarcode.TOO_LONG);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AB\u0000C", "AB\tC", "café", "AB​C", "١٢٣", "AB\u007fC"})
    void nonPrintableOrNonAsciiCharactersAre400(String code) {
        ApiCodeException e = invalid(code);
        assertThat(e.getCode()).isEqualTo("BARCODE_INVALID");
        assertThat(e.getMessage()).isEqualTo(ProductBarcode.BAD_CHARACTERS);
    }

    // ---------------------------------------------------------------- lookup

    @Test
    void lookupCode_isTrimmed_andUpcAMatchesTheStoredEan13() {
        assertThat(ProductBarcode.lookupCode("  012345678905 ")).isEqualTo("012345678905");
        assertThat(ProductBarcode.barcodeKeyForLookup("012345678905")).isEqualTo("0012345678905");
        assertThat(ProductBarcode.barcodeKeyForLookup("0012345678905")).isEqualTo("0012345678905");
        assertThat(ProductBarcode.barcodeKeyForLookup("Ab-12")).isEqualTo("Ab-12");
    }

    @Test
    void lookupWithAWrongCheckDigitIsNot400_itJustCannotMatchABarcode() {
        // a stored barcode always has a valid check digit, so only the SKU can still match such a code
        assertThat(ProductBarcode.barcodeKeyForLookup("4006381333932")).isNull();
    }

    @Test
    void lookupCodeBlankTooLongOrUnprintableIs400() {
        for (String bad : new String[]{null, "", "   ", "A".repeat(65), "AB\u0000C", "café"}) {
            assertThatThrownBy(() -> ProductBarcode.lookupCode(bad)).as(String.valueOf(bad))
                    .isInstanceOfSatisfying(ApiCodeException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                        assertThat(e.getCode()).isEqualTo("BARCODE_INVALID");
                    });
        }
        assertThat(ProductBarcode.lookupCode("A".repeat(64))).hasSize(64);
    }

    @Test
    void gs1CheckDigit() {
        assertThat(ProductBarcode.validGs1CheckDigit("4006381333931")).isTrue();
        assertThat(ProductBarcode.validGs1CheckDigit("96385074")).isTrue();
        assertThat(ProductBarcode.validGs1CheckDigit("012345678905")).isTrue();
        assertThat(ProductBarcode.validGs1CheckDigit("10012345678902")).isTrue();
        for (int d = 0; d <= 9; d++) {
            String candidate = "400638133393" + d;
            assertThat(ProductBarcode.validGs1CheckDigit(candidate)).as(candidate).isEqualTo(d == 1);
        }
    }

    @Test
    void inUseMessageNamesTheProduct() {
        ApiCodeException e = ProductBarcode.inUse("Cola 50cl", "COL-123-EA");
        assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(e.getCode()).isEqualTo("BARCODE_IN_USE");
        assertThat(e.getMessage()).isEqualTo("Barcode already used by \"Cola 50cl\" (SKU COL-123-EA)");
        assertThat(e.body()).containsOnlyKeys("code");
    }
}
