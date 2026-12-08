package com.app.notification;

/**
 * BRAND-02: the display name of the From header. A store name is chosen by the store's owner, so it can hold commas,
 * quotes, angle brackets or control characters; both transports put it in the header through here.
 */
final class SenderNames {

    private SenderNames() {
    }

    /** Control characters (CR / LF included, so no header can be injected) become spaces; blank is {@code null}. */
    static String clean(String name) {
        if (name == null) {
            return null;
        }
        String flat = name.replaceAll("\\p{Cntrl}", " ").replaceAll("\\s+", " ").strip();
        return flat.isEmpty() ? null : flat;
    }

    /** An RFC 5322 quoted-string: always quoted, with {@code \} and {@code "} escaped. */
    static String quoted(String cleanName) {
        return "\"" + cleanName.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
