package com.example.perfume_budget.entitlement;

import com.example.perfume_budget.platform.plan.PlanFeature;
import com.example.perfume_budget.support.TestPlans;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PLAN-09 (owner request 2026-12-04, plans.md 2 THEME_ADVANCED, theme-contract.md 5): the WHOLE theming feature is behind
 * THEME_ADVANCED. Without it every PUT that changes anything (or uploads a logo) is 402 NOT_IN_PLAN and nothing is stored; an
 * unchanged resend is 200. The storefront GET serves the platform default theme with its own ETag while the saved document stays
 * stored, and serves the saved document again as soon as the plan includes the feature. Two tenants: nothing crosses.
 */
class ThemePlanIntegrationTest extends AbstractEntitlementIntegrationTest {

    static final String URL = "/api/v1/theme";
    @org.springframework.beans.factory.annotation.Autowired com.example.perfume_budget.theme.ThemeCatalog catalog;
    T a;
    T b;

    @org.springframework.beans.factory.annotation.Autowired com.example.perfume_budget.theme.ThemeWriteRateLimiter limiter;

    @BeforeEach
    void setUp() {
        limiter.reset();
        a = tenant("thmplna");
        b = tenant("thmplnb");
        setPlan(a, TestPlans.GROWTH_ID, "ACTIVE", null);
        setPlan(b, TestPlans.GROWTH_ID, "ACTIVE", null);
    }

    @AfterEach
    void back() {
        setPlan(a, TestPlans.SCALE_ID, "TRIALING", Instant.now().plus(30, ChronoUnit.DAYS));
        setPlan(b, TestPlans.SCALE_ID, "TRIALING", Instant.now().plus(30, ChronoUnit.DAYS));
    }

    MockHttpServletResponse get(T t, String ifNoneMatch) throws Exception {
        var r = req(HttpMethod.GET, URL);
        if (ifNoneMatch != null) {
            r.header("If-None-Match", ifNoneMatch);
        }
        return send(t, null, r, null);
    }

    JsonNode served(T t) throws Exception {
        MockHttpServletResponse r = get(t, null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    MockHttpServletResponse put(T t, JsonNode doc) throws Exception {
        return send(t, t.admin(), req(HttpMethod.PUT, URL), doc.toString());
    }

    /** The stored document, read from the database (never from the GET, which may serve the default). */
    String storedRow(T t) {
        return string("SELECT theme::text FROM " + t.schema() + ".store_settings");
    }

    long storedVersion(T t) {
        return scalar("SELECT version FROM " + t.schema() + ".store_settings");
    }

    /** On GROWTH: saves a customised theme (another catalog theme, a banner) and returns it as stored. */
    ObjectNode customise(T t, String message) throws Exception {
        ObjectNode d = served(t).deepCopy();
        d.remove("revision");
        d.remove("updatedAt");
        d.put("themeId", otherTheme(d.path("themeId").asText()));
        // a known baseline whatever earlier tests stored: hero only (fixed heading), no story, no footer, no social, no logo
        ArrayNode home = (ArrayNode) d.get("pages").get("home");
        for (int i = home.size() - 1; i >= 0; i--) {
            if (!home.get(i).path("type").asText().equals("hero")) {
                home.remove(i);
            }
        }
        ((ObjectNode) home.get(0).get("props")).put("heading", "Welcome to our store");
        ((ObjectNode) d.get("pages")).set("footer", JSON.createArrayNode());
        d.putObject("social");
        ((ObjectNode) d.get("assets")).putNull("logo");
        home.add(JSON.readTree("{\"id\":\"announcement\",\"type\":\"banner\",\"props\":{\"message\":\"" + message + "\"},\"visible\":true,\"order\":1}"));
        MockHttpServletResponse r = put(t, d);
        assertThat(r.getStatus()).as("customised on Growth: " + r.getContentAsString()).isEqualTo(200);
        return (ObjectNode) body(r).get("data");
    }

    String otherTheme(String current) {
        return catalog.ids().stream().filter(id -> !id.equals(current) && catalog.isSelectable(id)).sorted().findFirst()
                .orElseThrow(() -> new IllegalStateException("no other catalog theme"));
    }

    static ObjectNode withoutStamps(JsonNode d) {
        ObjectNode c = d.deepCopy();
        c.remove("revision");
        c.remove("updatedAt");
        return c;
    }

    /** Every kind of change the owner listed, each applied to the stored document. */
    Map<String, UnaryOperator<ObjectNode>> changes(String otherThemeId) {
        Map<String, UnaryOperator<ObjectNode>> m = new LinkedHashMap<>();
        m.put("another catalog theme (colours, typography)", d -> d.put("themeId", otherThemeId));
        m.put("logo", d -> {
            ((ObjectNode) d.get("assets")).set("logo", JSON.createObjectNode().put("url", "https://res.cloudinary.com/demo/image/upload/x.png").put("alt", "Logo"));
            return d;
        });
        m.put("social link", d -> {
            d.putObject("social").put("instagram", "https://instagram.com/plan09");
            return d;
        });
        m.put("hero heading edited", d -> {
            ((ObjectNode) d.get("pages").get("home").get(0).get("props")).put("heading", "A new heading");
            return d;
        });
        m.put("banner hidden", d -> {
            ((ObjectNode) d.get("pages").get("home").get(1)).put("visible", false);
            return d;
        });
        m.put("banner removed", d -> {
            ((ArrayNode) d.get("pages").get("home")).remove(1);
            return d;
        });
        m.put("story added", d -> {
            ((ArrayNode) d.get("pages").get("home")).add(JSON.createObjectNode().put("id", "story").put("type", "story")
                    .put("visible", true).put("order", 2).set("props", JSON.createObjectNode().put("heading", "Us").put("body", "Text")));
            return d;
        });
        m.put("footer link groups", d -> {
            try {
                ((ObjectNode) d.get("pages")).set("footer", JSON.readTree("[{\"id\":\"footer\",\"type\":\"footer\",\"visible\":true,\"order\":0,"
                        + "\"props\":{\"linkGroups\":[{\"title\":\"Help\",\"links\":[{\"label\":\"FAQ\",\"href\":\"/faq\"}]}]}}]"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return d;
        });
        return m;
    }

    @Test
    void withoutTheFeature_everyKindOfChangeIs402_nothingStored_anUnchangedResendIs200() throws Exception {
        ObjectNode saved = customise(a, "Plan 09 A");
        String row = storedRow(a);
        long version = storedVersion(a);
        setPlan(a, TestPlans.STARTER_ID, "ACTIVE", null);
        for (var c : changes(otherTheme(saved.get("themeId").asText())).entrySet()) {
            MockHttpServletResponse r = put(a, c.getValue().apply(withoutStamps(saved)));
            assert402(r, "PLAN_UPGRADE_REQUIRED", PlanFeature.THEME_ADVANCED, "NOT_IN_PLAN", c.getKey());
            assertThat(storedRow(a)).as(c.getKey() + ": nothing stored").isEqualTo(row);
        }
        // the default document served by the GET is not the stored one: re-sending it is a change too
        MockHttpServletResponse asDefault = put(a, withoutStamps(served(a)));
        assert402(asDefault, "PLAN_UPGRADE_REQUIRED", PlanFeature.THEME_ADVANCED, "NOT_IN_PLAN", "the platform default over a customised theme");
        // the stored document unchanged, with or without the server stamps: never a 402
        MockHttpServletResponse same = put(a, withoutStamps(saved));
        assertThat(same.getStatus()).as(same.getContentAsString()).isEqualTo(200);
        MockHttpServletResponse stamped = put(a, saved);
        assertThat(stamped.getStatus()).as(stamped.getContentAsString()).isEqualTo(200);
        assertThat(storedVersion(a)).isGreaterThanOrEqualTo(version);
        assertThat(withoutStamps(JSON.readTree(storedRow(a)))).as("the content is unchanged").isEqualTo(withoutStamps(JSON.readTree(row)));
        // read-only mode (an ended Growth trial): SUBSCRIPTION_INACTIVE wins over the plan having the feature
        setPlan(a, TestPlans.GROWTH_ID, "CANCELED", null);
        assert402(put(a, changes(otherTheme("morrow")).get("social link").apply(withoutStamps(saved))), "PLAN_UPGRADE_REQUIRED", PlanFeature.THEME_ADVANCED,
                "SUBSCRIPTION_INACTIVE", "read-only");
    }

    @Test
    void withTheFeature_everyKindOfChangeIsStored() throws Exception {
        ObjectNode saved = customise(a, "Plan 09 G");
        for (var c : changes(otherTheme(saved.get("themeId").asText())).entrySet()) {
            ObjectNode before = withoutStamps(served(a));
            MockHttpServletResponse r = put(a, c.getValue().apply(before.deepCopy()));
            assertThat(r.getStatus()).as(c.getKey() + ": " + r.getContentAsString()).isIn(200, 400); // 400 = the change itself is invalid, never a plan refusal
            assertThat(r.getStatus()).as(c.getKey()).isNotEqualTo(402);
            if (r.getStatus() == 200) {
                assertThat(withoutStamps(body(r).get("data"))).as(c.getKey() + " stored").isNotEqualTo(before);
            }
            limiter.reset();
            customise(a, "Plan 09 G " + c.getKey().length()); // back to a document with a banner for the next change
        }
        setPlan(a, TestPlans.SCALE_ID, "ACTIVE", null);
        assertPassedTheGate(put(a, changes(otherTheme("morrow")).get("social link").apply(withoutStamps(served(a)))), "Scale");
    }

    @Test
    void aLogoUpload_withoutTheFeature_is402_beforeAnyUpload_evenWithAnUnchangedDocument() throws Exception {
        ObjectNode saved = customise(a, "Plan 09 L");
        String row = storedRow(a);
        setPlan(a, TestPlans.STARTER_ID, "ACTIVE", null);
        var multipart = MockMvcRequestBuilders.multipart(HttpMethod.PUT, URL)
                .file(new MockMultipartFile("theme", "theme.json", "application/json", withoutStamps(saved).toString().getBytes()))
                .file(new MockMultipartFile("logo", "logo.png", "image/png", new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 0}));
        MockHttpServletResponse r = send(a, a.admin(), multipart, null);
        assert402(r, "PLAN_UPGRADE_REQUIRED", PlanFeature.THEME_ADVANCED, "NOT_IN_PLAN", "logo upload");
        assertThat(storedRow(a)).isEqualTo(row);
    }

    @Test
    void theStorefront_servesTheDefaultWithoutTheFeature_keepsTheSavedDocument_andServesItAgainOnUpgrade_noStale304() throws Exception {
        ObjectNode saved = customise(a, "Plan 09 S");
        MockHttpServletResponse onGrowth = get(a, null);
        String savedEtag = onGrowth.getHeader("ETag");
        assertThat(savedEtag).matches("W/\"\\d+\"");
        assertThat(body(onGrowth).get("data").toString()).contains("Plan 09 S");
        String row = storedRow(a);
        // downgrade: applies at once
        setPlan(a, TestPlans.STARTER_ID, "ACTIVE", null);
        MockHttpServletResponse onStarter = get(a, null);
        assertThat(onStarter.getStatus()).isEqualTo(200);
        String defaultEtag = onStarter.getHeader("ETag");
        assertThat(defaultEtag).isEqualTo("W/\"default-" + storedVersion(a) + "\"");
        JsonNode def = body(onStarter).get("data");
        assertThat(def.get("themeId").asText()).isEqualTo("morrow");
        assertThat(def.toString()).doesNotContain("Plan 09 S").doesNotContain("banner");
        assertThat(def.get("revision")).isEqualTo(saved.get("revision"));
        assertThat(storedRow(a)).as("the saved document is kept untouched").isEqualTo(row);
        assertThat(get(a, savedEtag).getStatus()).as("the saved theme's ETag never revalidates the default").isEqualTo(200);
        assertThat(get(a, defaultEtag).getStatus()).isEqualTo(304);
        // the other tenant keeps its own saved theme
        customise(b, "Plan 09 B");
        assertThat(served(b).toString()).contains("Plan 09 B");
        assertThat(served(a).toString()).doesNotContain("Plan 09 B");
        // upgrade again: the saved document is served again, with its own ETag
        setPlan(a, TestPlans.GROWTH_ID, "TRIALING", Instant.now().plus(5, ChronoUnit.DAYS));
        MockHttpServletResponse back = get(a, null);
        assertThat(back.getHeader("ETag")).isEqualTo(savedEtag);
        assertThat(body(back).get("data").toString()).contains("Plan 09 S");
        assertThat(get(a, defaultEtag).getStatus()).as("the default's ETag never revalidates the saved theme").isEqualTo(200);
        assertThat(get(a, savedEtag).getStatus()).isEqualTo(304);
        // a lapsed trial (read-only) still has the plan's features for reading: the saved theme is served
        setPlan(a, TestPlans.GROWTH_ID, "CANCELED", null);
        assertThat(served(a).toString()).as("reads are never gated by the subscription status").contains("Plan 09 S");
    }

    @Test
    void oneTenantsPlan_neverDecidesAnothers_andAnotherTenantsAdminCannotWrite() throws Exception {
        customise(a, "Plan 09 X");
        ObjectNode savedB = customise(b, "Plan 09 Y");
        setPlan(a, TestPlans.STARTER_ID, "ACTIVE", null);
        assertThat(served(b).toString()).contains("Plan 09 Y");
        assertThat(get(b, null).getHeader("ETag")).doesNotContain("default");
        assertThat(put(b, changes(otherTheme("morrow")).get("social link").apply(withoutStamps(savedB))).getStatus()).isEqualTo(200);
        // A's admin token sent to B: refused before any plan check, nothing stored in B
        String rowB = storedRow(b);
        MockHttpServletResponse cross = send(b, a.admin(), req(HttpMethod.PUT, URL), withoutStamps(savedB).toString());
        assertThat(cross.getStatus()).as(cross.getContentAsString()).isIn(401, 403);
        assertThat(storedRow(b)).isEqualTo(rowB);
    }
}
