package com.example.perfume_budget.notification;

import java.util.Arrays;
import java.util.Objects;

/** One attached file (BILL-05: the invoice PDF). The bytes are never printed: {@link #toString()} shows only the name and size. */
public record MailAttachment(String filename, String contentType, byte[] content) {

    public MailAttachment {
        Objects.requireNonNull(filename, "filename");
        Objects.requireNonNull(contentType, "contentType");
        Objects.requireNonNull(content, "content");
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof MailAttachment a && filename.equals(a.filename) && contentType.equals(a.contentType)
                && Arrays.equals(content, a.content);
    }

    @Override
    public int hashCode() {
        return Objects.hash(filename, contentType, Arrays.hashCode(content));
    }

    @Override
    public String toString() {
        return "MailAttachment[" + filename + ", " + content.length + " bytes]";
    }
}
