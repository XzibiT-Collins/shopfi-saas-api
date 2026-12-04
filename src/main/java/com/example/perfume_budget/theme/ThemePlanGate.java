package com.example.perfume_budget.theme;

import com.example.perfume_budget.entitlement.EntitlementService;
import com.example.perfume_budget.platform.plan.PlanFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Component;


/**
 * PLAN-09 (owner request 2026-12-04, docs/api/plans.md section 2): the WHOLE theming / customisation feature is behind
 * {@code THEME_ADVANCED}. A {@code PUT /api/v1/theme} that changes anything, compared with the stored document on the canonical form
 * ({@link ThemeCanonicalizer}: {@code themeId} and so the tokens, colours / typography, logo and branding, social links, sections added,
 * removed, reordered, hidden or edited, the footer), or that uploads any image part (logo, background, hero image), is a gated write
 * ({@link EntitlementService#requireWrite}: {@code 402 PLAN_UPGRADE_REQUIRED} NOT_IN_PLAN without the feature, then
 * SUBSCRIPTION_INACTIVE in read-only mode). Re-sending the stored document unchanged is not a change (never a 402), like every other
 * content gate. Replaces the PLAN-02 allowlist of "advanced" items. The store name is not part of the theme (the tenant display name).
 */
@Component
public class ThemePlanGate {

    private final ThemeCatalog catalog;
    private final ThemeCanonicalizer canonicalizer;
    private final EntitlementService entitlementService;

    public ThemePlanGate(ThemeCatalog catalog, ThemeCanonicalizer canonicalizer, EntitlementService entitlementService) {
        this.catalog = catalog;
        this.canonicalizer = canonicalizer;
        this.entitlementService = entitlementService;
    }

    /**
     * @param submittedCanonical the canonical form of the request ({@link ThemeCanonicalizer#canonicalize})
     * @param storedResolved     the stored document as {@link ThemeCanonicalizer#resolveStored} returns it
     * @param uploads            true when the request carries at least one image part
     */
    public void check(ObjectNode submittedCanonical, JsonNode storedResolved, boolean uploads) {
        if (uploads || changes(submittedCanonical, storedResolved)) {
            entitlementService.requireWrite(PlanFeature.THEME_ADVANCED);
        }
    }

    /** True unless the request would store exactly what is stored (fails closed: any difference is a change). */
    boolean changes(ObjectNode submittedCanonical, JsonNode storedResolved) {
        ObjectNode submitted = submittedCanonical.deepCopy();
        submitted.remove(SERVER_STAMPS); // never stored from a request, so never a change (ThemeServiceImpl.normalize)
        return !storedCanonical(storedResolved).equals(submitted);
    }

    private static final java.util.List<String> SERVER_STAMPS = java.util.List.of("revision", "updatedAt");

    /** The stored document through the same canonical form (its own themeId and tokens are kept as they are). */
    ObjectNode storedCanonical(JsonNode storedResolved) {
        if (storedResolved == null || !storedResolved.isObject()) {
            return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode(); // nothing stored: all new
        }
        ObjectNode copy = ((ObjectNode) storedResolved).deepCopy();
        copy.remove("themeId"); // keep the stored theme and tokens (a legacy id is not selectable by a client)
        copy.remove(SERVER_STAMPS); // server-managed members, removed from a request too (ThemeServiceImpl.normalize)
        return canonicalizer.canonicalize(copy, storedResolved).document();
    }
}
