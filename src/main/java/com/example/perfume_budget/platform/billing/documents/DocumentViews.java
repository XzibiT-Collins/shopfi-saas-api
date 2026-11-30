package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.platform.billing.documents.DocumentModels.Amounts;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.DocumentView;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.LineItem;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.PlanView;
import com.example.perfume_budget.platform.billing.documents.DocumentModels.Row;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stored row to API shape. The personal-data redaction overlay (billing.md 10.6) is applied HERE, at read time: when the tenant has a
 * redaction the {@code member} block is {@code {"redacted": true}} for the JSON and the PDF alike; nothing stored changes.
 */
public final class DocumentViews {

    private static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> BUSINESS_KEYS = List.of("name", "address", "tin", "email", "phone", "footer");
    static final List<String> MEMBER_KEYS = List.of("shopName", "ownerName", "ownerEmail", "billingAddress");

    private DocumentViews() {
    }

    public static DocumentView of(Row r) {
        Amounts amounts = r.taxRateBps() == null
                ? new Amounts(r.net(), r.tax(), r.total(), null, null, null)
                : new Amounts(r.net(), r.tax(), r.total(), r.taxRateBps(), r.taxInclusive(), r.taxLabel());
        return new DocumentView(r.id(), r.type(), r.number(), r.issuedAt().truncatedTo(ChronoUnit.SECONDS), "GHS", r.reference(),
                r.paymentId(), r.adjustmentId(), r.relatedDocumentId(), r.type().equals("CREDIT_NOTE") ? "CREDITED" : "PAID",
                r.periodStart() == null ? null : r.periodStart().truncatedTo(ChronoUnit.SECONDS),
                r.periodEnd() == null ? null : r.periodEnd().truncatedTo(ChronoUnit.SECONDS),
                new PlanView(r.planCode(), r.planName(), r.planInterval()), lineItems(r.lineItems()), amounts,
                strings(r.business(), BUSINESS_KEYS), r.redacted() ? redactedMember() : new LinkedHashMap<>(strings(r.member(), MEMBER_KEYS)));
    }

    static Map<String, Object> redactedMember() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("redacted", true);
        return m;
    }

    /** The keys of {@code keys} that hold a non-blank string, in that order: an empty identity field is ABSENT (10.3). */
    static Map<String, String> strings(String json, List<String> keys) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            JsonNode n = JSON.readTree(json == null ? "{}" : json);
            for (String k : keys) {
                JsonNode v = n.get(k);
                if (v != null && v.isTextual() && !v.textValue().isBlank()) {
                    out.put(k, v.textValue());
                }
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("a stored document snapshot is not JSON");
        }
        return out;
    }

    static List<LineItem> lineItems(String json) {
        List<LineItem> items = new ArrayList<>();
        try {
            for (JsonNode n : JSON.readTree(json == null ? "[]" : json)) {
                items.add(new LineItem(n.path("description").asText(""), n.path("quantity").asInt(1), n.path("unitAmountPesewas").asLong(),
                        n.path("amountPesewas").asLong()));
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("stored line items are not JSON");
        }
        return items;
    }
}
