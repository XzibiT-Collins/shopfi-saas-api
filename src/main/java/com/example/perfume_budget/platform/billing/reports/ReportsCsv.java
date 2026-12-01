package com.example.perfume_budget.platform.billing.reports;

import java.time.temporal.ChronoUnit;

/**
 * Cell encoding of the export (billing.md 14.4). Every TEXT cell that starts with {@code =}, {@code +}, {@code -}, {@code @}, a tab
 * or a carriage return is prefixed with a single quote (spreadsheet formula injection, S9); fields containing a comma, quote or
 * line break are quoted per RFC 4180. Amount cells are integers produced by the server (a refund is a plain negative integer, the
 * only cell allowed to start with {@code -}) and are never passed through the text path.
 */
final class ReportsCsv {

    private ReportsCsv() {
    }

    static String text(String value) {
        if (value == null) {
            return "";
        }
        String v = value;
        if (!v.isEmpty()) {
            char c = v.charAt(0);
            if (c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r') {
                v = "'" + v;
            }
        }
        if (v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
            v = "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }

    static String line(ReportsRepository.ExportRow r) {
        return text(r.kind()) + "," + r.id() + "," + text(r.reference()) + "," + text(r.tenantSlug()) + "," + text(r.planCode()) + ","
                + text(r.purpose()) + "," + r.amountPesewas() + "," + text(r.currency()) + "," + r.occurredAt().truncatedTo(ChronoUnit.SECONDS) + "\r\n";
    }
}
