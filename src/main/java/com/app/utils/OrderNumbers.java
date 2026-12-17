package com.app.utils;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Order numbers typed by a person (ORDNUM-01). New numbers are {@code YYMMDD-XXXX}; people type them in any case and
 * often without the dash, so {@code 2612174k7q} means {@code 261217-4K7Q}. Older formats ({@code PB-...}, {@code WLK-...})
 * are only uppercased: they always carry a prefix, so they never look like a dashless new number.
 */
public final class OrderNumbers {

    /** A new-format number typed without its dash: 6 digits then 4 symbols. */
    private static final Pattern DASHLESS = Pattern.compile("(\\d{6})([0-9A-Z]{4})");

    private OrderNumbers() {
    }

    /** For an exact lookup: trimmed, uppercased, and a dashless new-format number gets its dash back. Null gives "". */
    public static String normalizeLookup(String typed) {
        if (typed == null) {
            return "";
        }
        String clean = typed.strip().toUpperCase(Locale.ROOT);
        Matcher m = DASHLESS.matcher(clean);
        return m.matches() ? m.group(1) + "-" + m.group(2) : clean;
    }

    /**
     * For a free-text search: the dashed form of a term that looks like a dashless new-format number, to be searched IN
     * ADDITION to the term itself (a 10-digit phone number has the same shape).
     */
    public static Optional<String> dashedAlternative(String term) {
        if (term == null) {
            return Optional.empty();
        }
        Matcher m = DASHLESS.matcher(term.strip().toUpperCase(Locale.ROOT));
        return m.matches() ? Optional.of(m.group(1) + "-" + m.group(2)) : Optional.empty();
    }
}
