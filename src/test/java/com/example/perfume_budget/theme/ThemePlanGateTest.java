package com.example.perfume_budget.theme;

import com.example.perfume_budget.entitlement.EntitlementService;
import com.example.perfume_budget.platform.plan.PlanFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static com.example.perfume_budget.theme.ThemeTestDocs.MAPPER;
import static com.example.perfume_budget.theme.ThemeTestDocs.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * PLAN-09 (plans.md section 2): every change of the theme (or any image upload) needs THEME_ADVANCED; compared on the canonical
 * form, so an unchanged resend is never gated.
 */
class ThemePlanGateTest {

    private final ThemeCatalog catalog = new ThemeCatalog(MAPPER);
    private final ThemeCanonicalizer canonicalizer = new ThemeCanonicalizer(catalog, MAPPER);
    private final EntitlementService entitlements = mock(EntitlementService.class);
    private final ThemePlanGate gate = new ThemePlanGate(catalog, canonicalizer, entitlements);

    /** The stored document as the GET path resolves it. */
    private ObjectNode stored(ObjectNode doc) {
        return canonicalizer.resolveStored(doc, ThemeTestDocs.defaults());
    }

    /** What a PUT of {@code submitted} over {@code stored} would store. */
    private ObjectNode canonical(ObjectNode submitted, ObjectNode storedResolved) {
        return canonicalizer.canonicalize(submitted, storedResolved).document();
    }

    /** A tenant that picked the catalog theme "morrow" and uses only basic sections. */
    private ObjectNode basic() {
        ObjectNode d = ThemeTestDocs.defaults();
        d.put("themeId", ThemeCatalog.DEFAULT_ID);
        d.set("tokens", catalog.tokens(ThemeCatalog.DEFAULT_ID));
        ArrayNode home = MAPPER.createArrayNode();
        d.get("pages").get("home").forEach(s -> {
            if (s.path("type").asText().equals("hero")) {
                home.add(s);
            }
        });
        ((ObjectNode) d.get("pages")).set("home", home);
        ((ObjectNode) d.get("pages")).set("footer", MAPPER.createArrayNode());
        return d;
    }

    private ObjectNode with(ObjectNode doc, String sectionJson) {
        ObjectNode c = doc.deepCopy();
        ((ArrayNode) c.get("pages").get("home")).add(json(sectionJson));
        return c;
    }

    private static final String BANNER = "{\"id\":\"announcement\",\"type\":\"banner\",\"props\":{\"message\":\"Hi\"},\"visible\":true,\"order\":1}";
    private static final String STORY = "{\"id\":\"story\",\"type\":\"story\",\"props\":{\"heading\":\"Us\",\"body\":\"Text\"},\"visible\":true,\"order\":2}";

    private boolean changes(ObjectNode submitted, ObjectNode storedResolved) {
        return gate.changes(canonical(submitted, storedResolved), storedResolved);
    }

    private static ObjectNode props(ObjectNode doc, int homeIndex) {
        return (ObjectNode) doc.get("pages").get("home").get(homeIndex).get("props");
    }

    @Test
    void resendingTheStoredDocumentUnchanged_isNotAChange_evenWithTheServerStamps() {
        ObjectNode s = stored(canonical(with(with(basic(), BANNER), STORY), stored(basic())));
        assertThat(changes(s.deepCopy(), s)).as("verbatim resend").isFalse();
        ObjectNode stamped = s.deepCopy().put("revision", 4).put("updatedAt", "2026-12-04T10:00:00Z");
        ObjectNode resend = stamped.deepCopy();
        resend.remove("revision");
        resend.remove("updatedAt"); // the service strips them from a request (normalize)
        assertThat(changes(resend, stamped)).as("stored with revision / updatedAt stamps").isFalse();
    }

    @Test
    void everyKindOfChangeIsAChange() {
        ObjectNode s = stored(canonical(with(with(basic(), BANNER), STORY), stored(basic())));
        ObjectNode heading = s.deepCopy();
        props(heading, 0).put("heading", "New heading");
        assertThat(changes(heading, s)).as("hero text").isTrue();
        ObjectNode theme = s.deepCopy();
        theme.put("themeId", "ocean");
        assertThat(changes(theme, s)).as("another catalog theme (tokens, colours, typography)").isTrue();
        ObjectNode logo = s.deepCopy();
        ((ObjectNode) logo.get("assets")).set("logo", json("{\"url\":\"https://res.cloudinary.com/demo/image/upload/shopfi/acme/branding/logo.png\",\"alt\":\"New\"}"));
        assertThat(changes(logo, s)).as("logo / branding").isTrue();
        ObjectNode social = s.deepCopy();
        social.set("social", json("{\"instagram\":\"https://instagram.com/acme\"}"));
        assertThat(changes(social, s)).as("social links").isTrue();
        assertThat(changes(with(basic(), BANNER), s)).as("a section removed (story)").isTrue();
        ObjectNode hidden = s.deepCopy();
        ((ObjectNode) hidden.get("pages").get("home").get(1)).put("visible", false);
        assertThat(changes(hidden, s)).as("a section hidden").isTrue();
        ObjectNode banner = s.deepCopy();
        props(banner, 1).put("message", "Other text");
        assertThat(changes(banner, s)).as("a section edited").isTrue();
        ObjectNode s0 = stored(basic());
        assertThat(changes(with(basic(), STORY), s0)).as("a section added").isTrue();
        ObjectNode footer = basic();
        ((ArrayNode) footer.get("pages").get("footer")).add(json("{\"id\":\"footer\",\"type\":\"footer\",\"props\":{\"linkGroups\":"
                + "[{\"title\":\"Help\",\"links\":[{\"label\":\"FAQ\",\"href\":\"/faq\"}]}]},\"visible\":true,\"order\":0}"));
        assertThat(changes(footer, s0)).as("the footer").isTrue();
    }

    @Test
    void aLegacyCustomThemeResentAsItIs_isNotAChange() {
        ObjectNode legacy = ThemeTestDocs.defaults(); // its tokens match no catalog theme: kept as the legacy theme
        legacy.remove("themeId");
        ((ObjectNode) legacy.get("tokens").get("colors")).put("primary", "#123456");
        ObjectNode s = stored(legacy);
        assertThat(s.get("themeId").asText()).isEqualTo(ThemeCatalog.LEGACY_ID);
        ObjectNode resend = s.deepCopy();
        resend.remove("themeId"); // the editor keeps the stored theme
        assertThat(changes(resend, s)).isFalse();
    }

    @Test
    void checkCallsTheEntitlementForAnyChangeOrUpload_neverForAnUnchangedResend() {
        ObjectNode s = stored(basic());
        gate.check(canonical(basic(), s), s, false);
        verify(entitlements, never()).requireWrite(PlanFeature.THEME_ADVANCED);
        gate.check(canonical(basic(), s), s, true); // an image part (logo, background, hero) is always a change
        verify(entitlements, org.mockito.Mockito.times(1)).requireWrite(PlanFeature.THEME_ADVANCED);
        ObjectNode edited = basic();
        props(edited, 0).put("heading", "Edited");
        gate.check(canonical(edited, s), s, false);
        verify(entitlements, org.mockito.Mockito.times(2)).requireWrite(PlanFeature.THEME_ADVANCED);
    }
}
