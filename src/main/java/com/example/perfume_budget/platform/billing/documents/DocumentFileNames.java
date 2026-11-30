package com.example.perfume_budget.platform.billing.documents;

/**
 * The file name of a document PDF (billing.md 10.4, 21 item 29). A number format is operator-typed data
 * ({@code ../../{NNNNNN}} is a VALID format), so the number never reaches a header as it is: only {@code A-Za-z0-9._-} survive,
 * every other character becomes {@code _}, a run of dots (a {@code ..} path segment) becomes one {@code _}, and a leading dot (a hidden file)
 * is replaced; the result is bounded and never empty.
 */
public final class DocumentFileNames {

    static final int MAX_BASE = 80;

    private DocumentFileNames() {
    }

    public static String sanitise(String number) {
        StringBuilder b = new StringBuilder();
        if (number != null) {
            for (int i = 0; i < number.length() && b.length() < MAX_BASE; i++) {
                char c = number.charAt(i);
                boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
                b.append(ok ? c : '_');
            }
        }
        String s = b.toString().replaceAll("\\.{2,}", "_");
        if (s.startsWith(".")) {
            s = "_" + s.substring(1);
        }
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1) + "_";
        }
        return s.isEmpty() ? "document" : s;
    }

    /** {@code <sanitised number>.pdf}. */
    public static String pdfName(String number) {
        return sanitise(number) + ".pdf";
    }

    /** The exact {@code Content-Disposition} value of the PDF download. */
    public static String contentDisposition(String number) {
        return "attachment; filename=\"" + pdfName(number) + "\"";
    }
}
