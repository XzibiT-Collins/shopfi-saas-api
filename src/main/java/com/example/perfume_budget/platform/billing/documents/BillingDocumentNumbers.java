package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.platform.billing.settings.NextNumberSource;
import com.example.perfume_budget.platform.billing.settings.NumberFormats;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * The real {@link NextNumberSource} (billing.md 10.2): counters per (document type, year) in
 * {@code master.billing_document_counters}. {@link #next} is the read-only preview of the settings view;
 * {@link #allocate} takes the next number inside the ISSUING transaction (the counter row stays locked until it ends, so
 * numbers are unique and gapless within committed transactions; a rolled-back transaction gives its number back).
 * BILL-05 renders the document and calls {@link #allocate}.
 */
@Component
public class BillingDocumentNumbers implements NextNumberSource {

    private final JdbcTemplate jdbc;

    public BillingDocumentNumbers(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(readOnly = true)
    public long next(DocumentType type, int year) {
        List<Long> v = jdbc.queryForList("SELECT next_value FROM master.billing_document_counters WHERE type = ? AND year = ?",
                Long.class, type.name(), year);
        return v.isEmpty() ? 1 : v.get(0);
    }

    /** Takes the next counter value (atomic upsert, locks the row until commit). */
    @Transactional(propagation = Propagation.MANDATORY)
    public long allocateCounter(DocumentType type, int year) {
        Long n = jdbc.queryForObject("INSERT INTO master.billing_document_counters (type, year, next_value) VALUES (?, ?, 2) "
                + "ON CONFLICT (type, year) DO UPDATE SET next_value = master.billing_document_counters.next_value + 1 "
                + "RETURNING next_value - 1", Long.class, type.name(), year);
        return n == null ? -1 : n;
    }

    /** The rendered number of the next allocation under {@code format} (literal substitution only). */
    @Transactional(propagation = Propagation.MANDATORY)
    public String allocate(DocumentType type, int year, String format) {
        return NumberFormats.render(format, year, allocateCounter(type, year));
    }
}
