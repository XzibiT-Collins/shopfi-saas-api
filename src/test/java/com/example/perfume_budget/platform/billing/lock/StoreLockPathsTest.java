package com.example.perfume_budget.platform.billing.lock;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.perfume_budget.platform.billing.NotificationKind;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;

/** PLAN-07a (billing.md 7.13.2): exactly the documented routes are exempt from the lock, and only staff are ever locked. */
class StoreLockPathsTest {

    @Test
    void billingAuthAndThePlanPanel_areExempt_forEveryMethodWhereDocumented() {
        for (String m : List.of("GET", "POST", "PUT", "DELETE", "PATCH")) {
            assertThat(StoreLockPaths.exempt(m, "/api/v1/admin/billing/summary")).isTrue();
            assertThat(StoreLockPaths.exempt(m, "/api/v1/admin/billing/first-payment")).isTrue();
            assertThat(StoreLockPaths.exempt(m, "/api/v1/admin/billing")).isTrue();
            assertThat(StoreLockPaths.exempt(m, "/api/v1/auth/me")).isTrue();
            assertThat(StoreLockPaths.exempt(m, "/api/v1/auth/logout")).isTrue();
        }
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/admin/subscription")).isTrue();
        assertThat(StoreLockPaths.exempt("HEAD", "/api/v1/admin/subscription")).isTrue();
        assertThat(StoreLockPaths.exempt("POST", "/api/v1/admin/subscription")).isFalse();
    }

    @Test
    void lookalikePrefixes_areNotExempt() {
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/admin/billingx")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/admin/billing-report")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/authx/me")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/admin/subscription/extra")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/admin/front-desk/users")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", "/x/api/v1/admin/billing/summary")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", null)).isFalse();
    }

    @Test
    void theStorefrontReads_areExempt_readsOnly_andNeverTheAdminCatalog() {
        for (String p : List.of("/api/v1/theme", "/api/v1/category/all", "/api/v1/product/featured", "/api/v1/product/listing",
                "/api/v1/product/search", "/api/v1/product/by-ids", "/api/v1/product/some-slug")) {
            assertThat(StoreLockPaths.exempt("GET", p)).as(p).isTrue();
            assertThat(StoreLockPaths.exempt("POST", p)).as("POST " + p).isFalse();
            assertThat(StoreLockPaths.exempt("DELETE", p)).as("DELETE " + p).isFalse();
        }
        assertThat(StoreLockPaths.exempt("POST", "/api/v1/product/some-slug/view")).isTrue();
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/product/some-slug/view")).isFalse();
        assertThat(StoreLockPaths.exempt("POST", "/api/v1/product//view")).isFalse();
        assertThat(StoreLockPaths.exempt("POST", "/api/v1/product/a/b/view")).isFalse();
        assertThat(StoreLockPaths.exempt("POST", "/api/v1/product/add-product")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/product/admin/listing")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/product/main/5")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/product/")).isFalse();
        assertThat(StoreLockPaths.exempt("GET", "/api/v1/category/5")).isFalse();
        assertThat(StoreLockPaths.exempt("PUT", "/api/v1/product/update/5")).isFalse();
    }

    @Test
    void onlyAdminAndFrontDesk_areStaff() {
        assertThat(StoreLockInterceptor.staff(new UsernamePasswordAuthenticationToken("a", "x", AuthorityUtils.createAuthorityList("ROLE_ADMIN")))).isTrue();
        assertThat(StoreLockInterceptor.staff(new UsernamePasswordAuthenticationToken("f", "x", AuthorityUtils.createAuthorityList("ROLE_FRONT_DESK")))).isTrue();
        assertThat(StoreLockInterceptor.staff(new UsernamePasswordAuthenticationToken("c", "x", AuthorityUtils.createAuthorityList("ROLE_CUSTOMER")))).isFalse();
        assertThat(StoreLockInterceptor.staff(new UsernamePasswordAuthenticationToken("p", "x", AuthorityUtils.createAuthorityList("ROLE_SUPER_ADMIN")))).isFalse();
        assertThat(StoreLockInterceptor.staff(new UsernamePasswordAuthenticationToken("u", "x"))).as("not authenticated").isFalse();
        assertThat(StoreLockInterceptor.staff(new AnonymousAuthenticationToken("k", "anon", AuthorityUtils.createAuthorityList("ROLE_ADMIN")))).isFalse();
        assertThat(StoreLockInterceptor.staff(null)).isFalse();
    }

    @Test
    void theRefusal_isThe402WithTheOneCode_andTheNotificationKindIsRenamed() {
        var e = StoreLock.refusal();
        assertThat(e.getStatus().value()).isEqualTo(402);
        assertThat(e.getCode()).isEqualTo("FIRST_PAYMENT_REQUIRED");
        assertThat(e.getMessage()).isEqualTo("Complete your first payment to open your store.");
        List<String> kinds = Arrays.stream(NotificationKind.values()).map(Enum::name).toList();
        assertThat(kinds).contains("FIRST_PAYMENT_REQUIRED").doesNotContain("TRIAL_NOT_GRANTED");
    }
}
