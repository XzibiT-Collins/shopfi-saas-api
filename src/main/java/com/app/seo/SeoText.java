package com.app.seo;

/**
 * SEO-01: the one rule for owner-typed search-engine text (store and product SEO title / meta description, product
 * image alt text). Stored as ONE line of plain text: control characters (C0, C1), invisible format characters
 * (zero-width, bidi overrides, BOM) are removed, every whitespace run (line breaks and U+2028/U+2029 included) becomes
 * one space, and the result is trimmed; blank means "none" (null). Markup is NOT interpreted or removed: escaping is
 * the renderer's job (React text nodes, the JSON-LD serialiser). The limits are the hard ones (database column sizes of
 * tenant V52); the admin UI warns above {@link #TITLE_RECOMMENDED} for titles.
 */
public final class SeoText {

    /** Hard limit of an SEO title (search engines show about 60 characters; above that the admin UI warns). */
    public static final int TITLE_MAX = 70;
    public static final int TITLE_RECOMMENDED = 60;
    public static final int DESCRIPTION_MAX = 160;
    public static final int ALT_MAX = 150;

    public static final String TITLE_TOO_LONG = "SEO title must be at most " + TITLE_MAX + " characters";
    public static final String DESCRIPTION_TOO_LONG = "Meta description must be at most " + DESCRIPTION_MAX + " characters";
    public static final String ALT_TOO_LONG = "Image alt text must be at most " + ALT_MAX + " characters";

    private SeoText() {
    }

    /** The cleaned single-line text, or null when nothing visible is left. */
    public static String clean(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(raw.length());
        boolean pendingSpace = false;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == ' ' || cp == ' ') {
                pendingSpace = out.length() > 0;
                continue;
            }
            int type = Character.getType(cp);
            if (type == Character.CONTROL || type == Character.FORMAT || type == Character.UNASSIGNED
                    || type == Character.PRIVATE_USE || type == Character.SURROGATE) {
                continue;
            }
            if (pendingSpace) {
                out.append(' ');
                pendingSpace = false;
            }
            out.appendCodePoint(cp);
        }
        return out.length() == 0 ? null : out.toString();
    }
}
