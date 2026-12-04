package com.example.perfume_budget.theme;

import com.example.perfume_budget.entitlement.EntitlementService;
import com.example.perfume_budget.platform.plan.PlanFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;

/**
 * PLAN-09 (owner answer 2026-12-04, theme-contract.md 5, plans.md section 2): what {@code GET /api/v1/theme} serves. A store whose plan
 * includes {@code THEME_ADVANCED} gets its saved theme; any other store is served the PLATFORM DEFAULT theme as-is, from the very next
 * request after a plan change, a lapse or a downgrade (the plan is read through the generation-guarded entitlement cache), and for stores
 * already on such plans. The saved document is never touched or deleted: it is served again as soon as the plan includes the feature.
 * The served default carries the stored {@code revision} / {@code updatedAt} and an ETag of its own ({@code W/"default-<version>"}), so a
 * client or cache holding the saved theme's ETag never gets a {@code 304} for the default and the reverse.
 */
@Component
public class StorefrontTheme {

    /** The served theme: the snapshot and whether it is the platform default served in place of the saved document. */
    public record Served(ThemeSnapshot snapshot, boolean platformDefault) {
        public String etag() {
            return platformDefault ? "W/\"default-" + snapshot.version() + "\"" : snapshot.etag();
        }
    }

    private final ThemeService themes;
    private final ThemeStore store;
    private final ThemeCanonicalizer canonicalizer;
    private final EntitlementService entitlements;

    public StorefrontTheme(ThemeService themes, ThemeStore store, ThemeCanonicalizer canonicalizer, EntitlementService entitlements) {
        this.themes = themes;
        this.store = store;
        this.canonicalizer = canonicalizer;
        this.entitlements = entitlements;
    }

    public Served current() {
        ThemeSnapshot saved = themes.getActiveTheme(); // cached per tenant (the saved document)
        if (entitlements.planIncludes(PlanFeature.THEME_ADVANCED)) {
            return new Served(saved, false);
        }
        JsonNode savedDoc = saved.theme();
        ObjectNode defaults = (ObjectNode) store.defaultDocument();
        ObjectNode doc = canonicalizer.resolveStored(defaults, store.defaultDocument());
        if (savedDoc.has("revision")) {
            doc.set("revision", savedDoc.get("revision"));
        }
        if (savedDoc.has("updatedAt")) {
            doc.set("updatedAt", savedDoc.get("updatedAt"));
        }
        return new Served(new ThemeSnapshot(doc.toString(), saved.version()), true);
    }
}
