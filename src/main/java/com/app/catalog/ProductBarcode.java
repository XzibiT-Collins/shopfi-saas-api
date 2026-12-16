package com.app.catalog;

import com.app.exception.ApiCodeException;
import org.springframework.http.HttpStatus;

import java.util.Locale;

/**
 * BARCODE-01: the one rule for a product barcode (docs/api/catalog.md, "Barcodes"). The server normalises on write AND
 * on lookup, so clients send what the scanner typed.
 * <ul>
 *   <li>Surrounding whitespace is removed; nothing left means "no barcode" (null).</li>
 *   <li>All ASCII digits with 8, 12, 13 or 14 of them (EAN-8, UPC-A, EAN-13, GTIN-14): the GS1 mod-10 check digit must
 *       be right, else 400 {@code BARCODE_INVALID}. A 12-digit UPC-A is stored as the 13-digit EAN-13 with a leading 0,
 *       so {@code 012345678905} and {@code 0012345678905} are the same code.</li>
 *   <li>Anything else (Code 128 / Code 39 style): 1..64 printable ASCII characters (space to {@code ~}), stored as typed
 *       (case kept) and compared case-insensitively ({@link #matchKey}, the {@code lower(barcode)} unique index of tenant
 *       V53).</li>
 * </ul>
 */
public final class ProductBarcode {

    public static final int MAX_LENGTH = 64;

    public static final String BARCODE_INVALID = "BARCODE_INVALID";
    public static final String BARCODE_IN_USE = "BARCODE_IN_USE";
    public static final String PRODUCT_CODE_NOT_FOUND = "PRODUCT_CODE_NOT_FOUND";

    public static final String CHECK_DIGIT_WRONG = "Check digit is wrong - re-scan or retype the barcode";
    public static final String TOO_LONG = "Barcode must be at most " + MAX_LENGTH + " characters";
    public static final String BAD_CHARACTERS =
            "Barcode may only contain letters, digits, spaces and standard symbols (printable ASCII)";
    public static final String LOOKUP_CODE_REQUIRED = "Enter a barcode or SKU of at most " + MAX_LENGTH + " characters";
    public static final String IN_USE_UNKNOWN_HOLDER = "Barcode already used by another product";
    public static final String NOT_FOUND = "No product has this barcode or SKU";

    private ProductBarcode() {
    }

    /** The canonical form to store, or null for a null / blank value. Throws 400 {@code BARCODE_INVALID}. */
    public static String normalise(String raw) {
        if (raw == null) {
            return null;
        }
        String code = raw.strip();
        if (code.isEmpty()) {
            return null;
        }
        if (code.length() > MAX_LENGTH) {
            throw invalid(TOO_LONG);
        }
        if (!printableAscii(code)) {
            throw invalid(BAD_CHARACTERS);
        }
        if (isGs1Length(code) && allDigits(code)) {
            if (!validGs1CheckDigit(code)) {
                throw invalid(CHECK_DIGIT_WRONG);
            }
            return code.length() == 12 ? "0" + code : code;
        }
        return code;
    }

    /** The key two barcodes are compared by (the unique index is on {@code lower(barcode)}); null for null. */
    public static String matchKey(String canonical) {
        return canonical == null ? null : canonical.toLowerCase(Locale.ROOT);
    }

    /** The trimmed lookup code: 1..64 printable ASCII characters, else 400 {@code BARCODE_INVALID}. */
    public static String lookupCode(String raw) {
        String code = raw == null ? "" : raw.strip();
        if (code.isEmpty() || code.length() > MAX_LENGTH) {
            throw invalid(LOOKUP_CODE_REQUIRED);
        }
        if (!printableAscii(code)) {
            throw invalid(BAD_CHARACTERS);
        }
        return code;
    }

    /**
     * The canonical barcode a (trimmed, valid) lookup code can match, or null when it cannot be a stored barcode
     * (GS1 digits with a wrong check digit): such a code can still match a SKU, so the lookup does not answer 400.
     */
    public static String barcodeKeyForLookup(String code) {
        try {
            return normalise(code);
        } catch (ApiCodeException wrongCheckDigit) {
            return null;
        }
    }

    /** GS1 mod-10: weights 3,1,3,... from the digit left of the check digit; the check digit makes the sum a multiple of 10. */
    static boolean validGs1CheckDigit(String digits) {
        int sum = 0;
        int last = digits.length() - 1;
        for (int i = last - 1, w = 3; i >= 0; i--, w = 4 - w) {
            sum += (digits.charAt(i) - '0') * w;
        }
        return (10 - sum % 10) % 10 == digits.charAt(last) - '0';
    }

    /** 409 {@code BARCODE_IN_USE} naming the product that has the barcode. */
    public static ApiCodeException inUse(String productName, String sku) {
        return new ApiCodeException(HttpStatus.CONFLICT, BARCODE_IN_USE,
                "Barcode already used by \"" + productName + "\" (SKU " + sku + ")");
    }

    /** 409 {@code BARCODE_IN_USE} when the holder could not be read (it was deleted right after the clash). */
    public static ApiCodeException inUseByUnknown() {
        return new ApiCodeException(HttpStatus.CONFLICT, BARCODE_IN_USE, IN_USE_UNKNOWN_HOLDER);
    }

    public static ApiCodeException notFound() {
        return new ApiCodeException(HttpStatus.NOT_FOUND, PRODUCT_CODE_NOT_FOUND, NOT_FOUND);
    }

    private static ApiCodeException invalid(String message) {
        return new ApiCodeException(HttpStatus.BAD_REQUEST, BARCODE_INVALID, message);
    }

    private static boolean isGs1Length(String code) {
        int n = code.length();
        return n == 8 || n == 12 || n == 13 || n == 14;
    }

    private static boolean allDigits(String code) {
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean printableAscii(String code) {
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }
}
