package com.example.perfume_budget.tenantauth;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * RECEIPT-02: {@code GET /auth/me} (and {@code data.auth} of login) carries {@code shopName}, the registered name of the
 * shop the request resolved to ({@code master.tenants.display_name}). Real app + Postgres, tenants acme and bravo with
 * distinct registered names; pins docs/api/auth-me.md.
 */
class AuthMeShopNameIntegrationTest extends AbstractTenantWebTest {

    private static final String ME = "/api/v1/auth/me";
    private static final String ACME_NAME = "Acme Perfume House";
    private static final String BRAVO_NAME = "Bravo Scents & Co.";

    @BeforeEach
    void names() {
        jdbc.update("UPDATE master.tenants SET display_name = ? WHERE slug = 'acme'", ACME_NAME);
        jdbc.update("UPDATE master.tenants SET display_name = ? WHERE slug = 'bravo'", BRAVO_NAME);
    }

    @AfterEach
    void restoreNames() {
        // the shared fixtures register display_name = slug (TestTenants)
        jdbc.update("UPDATE master.tenants SET display_name = slug WHERE slug IN ('acme','bravo')");
    }

    private Cookie adminCookie(String slug, String email) throws Exception {
        MvcResult login = loginPassword(slug, email, acme.adminPassword());
        assertThat(login.getResponse().getStatus()).as(login.getResponse().getContentAsString()).isEqualTo(200);
        return cookie("accessToken", setCookieValue(login, "accessToken"));
    }

    private long user(String schema, String email, String role) {
        return jdbc.queryForObject("INSERT INTO " + schema + ".users (full_name, email, password, roles, is_active, email_verified, created_at) "
                + "VALUES ('Someone', ?, 'x', ?, true, true, now()) RETURNING id", Long.class, email, role);
    }

    private MvcResult me(Cookie who, String tenantHeader, String origin) throws Exception {
        MockHttpServletRequestBuilder b = get(ME);
        if (tenantHeader != null) b.header("X-Tenant-ID", tenantHeader);
        if (origin != null) b.header("Origin", origin);
        if (who != null) b.cookie(who);
        return mvc.perform(b).andReturn();
    }

    private JsonNode data(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return json.readTree(r.getResponse().getContentAsString()).get("data");
    }

    @Test
    void eachTenantGetsItsOwnRegisteredName_forEveryRole_andNeverTheOtherShops() throws Exception {
        Cookie acmeAdmin = adminCookie("acme", acme.adminEmail());
        Cookie bravoAdmin = adminCookie("bravo", bravo.adminEmail());
        long deskId = user("tenant_acme", "desk@shopname.test", "FRONT_DESK");
        Cookie acmeDesk = cookie("accessToken", tenants.runAs(acme,
                () -> jwtUtil.generateAccessToken("desk@shopname.test", "FRONT_DESK", deskId, "Desk")));
        long shopperId = user("tenant_bravo", "shopper@shopname.test", "CUSTOMER");
        Cookie bravoShopper = cookie("accessToken", tenants.runAs(bravo,
                () -> jwtUtil.generateAccessToken("shopper@shopname.test", "CUSTOMER", shopperId, "Shopper")));

        assertThat(data(me(acmeAdmin, "acme", null)).get("shopName").asText()).isEqualTo(ACME_NAME);
        assertThat(data(me(acmeDesk, "acme", null)).get("shopName").asText()).isEqualTo(ACME_NAME);
        assertThat(data(me(bravoAdmin, "bravo", null)).get("shopName").asText()).isEqualTo(BRAVO_NAME);
        assertThat(data(me(bravoShopper, "bravo", null)).get("shopName").asText()).isEqualTo(BRAVO_NAME);

        // resolved from the browser host (verified custom domain), no dev header: same answer
        assertThat(data(me(acmeAdmin, null, "https://" + ACME_DOMAIN)).get("shopName").asText()).isEqualTo(ACME_NAME);
        assertThat(data(me(bravoAdmin, null, "https://" + BRAVO_DOMAIN)).get("shopName").asText()).isEqualTo(BRAVO_NAME);

        // a token of one shop replayed against the other shop is refused and leaks neither name
        for (MvcResult cross : new MvcResult[]{me(acmeAdmin, "bravo", null), me(bravoAdmin, "acme", null),
                me(acmeDesk, null, "https://" + BRAVO_DOMAIN)}) {
            assertThat(cross.getResponse().getStatus()).isEqualTo(401);
            assertThat(cross.getResponse().getContentAsString()).doesNotContain(ACME_NAME).doesNotContain(BRAVO_NAME);
        }
    }

    @Test
    void loginAnswersTheSameShopNameInDataAuth() throws Exception {
        MvcResult login = loginPassword("bravo", bravo.adminEmail(), bravo.adminPassword());
        assertThat(login.getResponse().getStatus()).isEqualTo(200);
        JsonNode auth = json.readTree(login.getResponse().getContentAsString()).get("data").get("auth");
        assertThat(auth.get("shopName").asText()).isEqualTo(BRAVO_NAME);
    }

    @Test
    void aChangeOfTheRegisteredNameShowsOnTheNextMe_sameToken() throws Exception {
        Cookie acmeAdmin = adminCookie("acme", acme.adminEmail());
        assertThat(data(me(acmeAdmin, "acme", null)).get("shopName").asText()).isEqualTo(ACME_NAME);
        // there is no rename endpoint today (platform console or tenant); the master row is the source of truth
        jdbc.update("UPDATE master.tenants SET display_name = 'Acme Renamed' WHERE slug = 'acme'");
        assertThat(data(me(acmeAdmin, "acme", null)).get("shopName").asText()).isEqualTo("Acme Renamed");
        assertThat(data(adminCookieMe("bravo")).get("shopName").asText()).as("the other shop is untouched").isEqualTo(BRAVO_NAME);
    }

    private MvcResult adminCookieMe(String slug) throws Exception {
        return me(adminCookie(slug, "admin@" + slug + ".test"), slug, null);
    }

    @Test
    void aBlankRegisteredNameIsNull_soClientsFallBack() throws Exception {
        Cookie acmeAdmin = adminCookie("acme", acme.adminEmail());
        jdbc.update("UPDATE master.tenants SET display_name = '   ' WHERE slug = 'acme'");
        JsonNode d = data(me(acmeAdmin, "acme", null));
        assertThat(d.has("shopName")).as("the field is always present").isTrue();
        assertThat(d.get("shopName").isNull()).isTrue();
        jdbc.update("UPDATE master.tenants SET display_name = '  Acme Padded  ' WHERE slug = 'acme'");
        assertThat(data(me(acmeAdmin, "acme", null)).get("shopName").asText()).isEqualTo("Acme Padded");
    }

    @Test
    void noTenantBound_meIsRefusedBeforeTheController_andNamesNoShop() throws Exception {
        Cookie acmeAdmin = adminCookie("acme", acme.adminEmail());
        MvcResult none = me(acmeAdmin, null, null);
        assertThat(none.getResponse().getStatus()).isEqualTo(401);
        assertThat(none.getResponse().getContentAsString()).doesNotContain(ACME_NAME);
        MvcResult anonymous = me(null, "acme", null);
        assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        assertThat(anonymous.getResponse().getContentAsString()).doesNotContain(ACME_NAME);
    }
}
