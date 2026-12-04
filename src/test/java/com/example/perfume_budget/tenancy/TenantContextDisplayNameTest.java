package com.example.perfume_budget.tenancy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** RECEIPT-02: the registered shop name carried by the request's tenant identity (source of {@code shopName} on /auth/me). */
class TenantContextDisplayNameTest {

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void aResolvedTenantCarriesItsRegisteredName() {
        TenantContext.set(TenantIdentity.tenant(7L, "acme", "tenant_acme", "Acme Perfume House"));
        assertThat(TenantContext.getDisplayName()).isEqualTo("Acme Perfume House");
        TenantContext.set(TenantIdentity.tenant(7L, "acme", "tenant_acme", "  Padded  "));
        assertThat(TenantContext.getDisplayName()).isEqualTo("Padded");
    }

    @Test
    void noTenant_platform_neutral_blankOrUnknownName_areNull() {
        assertThat(TenantContext.getDisplayName()).as("nothing bound").isNull();
        TenantContext.set(TenantIdentity.platform());
        assertThat(TenantContext.getDisplayName()).as("platform").isNull();
        TenantContext.set(new TenantIdentity(TenantContext.PLATFORM_SLUG, TenantContext.DEFAULT_SCHEMA, TenantScope.PLATFORM, null, "Leak"));
        assertThat(TenantContext.getDisplayName()).as("platform scope never answers a name").isNull();
        TenantContext.set(TenantIdentity.template());
        assertThat(TenantContext.getDisplayName()).as("neutral").isNull();
        TenantContext.set(new TenantIdentity(null, TenantContext.DEFAULT_SCHEMA, TenantScope.TENANT, null, "Leak"));
        assertThat(TenantContext.getDisplayName()).as("neutral (no slug) never answers a name").isNull();
        TenantContext.set(TenantIdentity.tenant(7L, "acme", "tenant_acme", "   "));
        assertThat(TenantContext.getDisplayName()).as("blank").isNull();
        TenantContext.set(TenantIdentity.tenant(7L, "acme", "tenant_acme"));
        assertThat(TenantContext.getDisplayName()).as("built without the row").isNull();
    }

    @Test
    void theNameIsNotPartOfTheTenantBinding() {
        assertThat(TenantIdentity.tenant(7L, "acme", "tenant_acme", "Old"))
                .isEqualTo(TenantIdentity.tenant(7L, "acme", "tenant_acme", "New"))
                .isEqualTo(TenantIdentity.tenant("acme", "tenant_acme"))
                .hasSameHashCodeAs(TenantIdentity.tenant("acme", "tenant_acme"));
    }

    @Test
    void theRequestResolverCopiesTheNameFromTheResolvedRow() throws Exception {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/com/example/perfume_budget/tenancy/RequestTenantResolver.java"));
        assertThat(src).contains("TenantIdentity.tenant(tenant.getId(), tenant.getSlug(), tenant.getSchemaName(), tenant.getDisplayName())");
    }
}
