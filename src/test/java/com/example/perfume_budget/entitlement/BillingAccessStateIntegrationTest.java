package com.example.perfume_budget.entitlement;

import com.example.perfume_budget.platform.enums.SubscriptionStatus;
import com.example.perfume_budget.support.AbstractPostgresIntegrationTest;
import com.example.perfume_budget.support.PostgresTestDatabase;
import com.example.perfume_budget.support.TestTenants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-01b AC / contract 3.4: the REAL {@link TenantAccessStateSource} over the {@code tenants} projection columns; accessState and
 * billing mode drive {@code readOnly}; the source is mandatory; the cache key version is v2.
 */
class BillingAccessStateIntegrationTest extends AbstractPostgresIntegrationTest {

    @Autowired EntitlementService entitlements;
    @Autowired TenantAccessStateSource source;
    @Autowired TestTenants tenants;
    @Autowired ApplicationContext context;

    private long tenantId() throws Exception {
        tenants.ensureTenant("billaccess");
        return one("SELECT id FROM master.tenants WHERE slug = 'billaccess'");
    }

    private static long one(String sql) throws Exception {
        try (Connection c = PostgresTestDatabase.connect(); PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void set(long id, String status, String access, boolean managed, Instant trialEnd) throws Exception {
        try (Connection c = PostgresTestDatabase.connect(); PreparedStatement ps = c.prepareStatement(
                "UPDATE master.tenants SET subscription_status = ?, access_state = ?, billing_managed = ?, trial_ends_at = ? WHERE id = ?")) {
            ps.setString(1, status);
            ps.setString(2, access);
            ps.setBoolean(3, managed);
            ps.setTimestamp(4, trialEnd == null ? null : java.sql.Timestamp.from(trialEnd));
            ps.setLong(5, id);
            ps.executeUpdate();
        }
    }

    @AfterEach
    void restore() throws Exception {
        set(tenantId(), "TRIALING", "FULL", false, null);
    }

    private boolean readOnly(long id) {
        return entitlements.loadState(id).orElseThrow().readOnlyAt(Instant.now());
    }

    @Test
    void theSourceReadsTheProjectionColumns() throws Exception {
        long id = tenantId();
        set(id, "ACTIVE", "GRACE", true, null);
        assertThat(source.load(id)).isEqualTo(new TenantAccessStateSource.Projection(AccessState.GRACE, true));
        set(id, "ACTIVE", "READ_ONLY", false, null);
        assertThat(source.load(id)).isEqualTo(new TenantAccessStateSource.Projection(AccessState.READ_ONLY, false));
        assertThat(source).isInstanceOf(TenantsProjectionAccessStateSource.class);
    }

    @Test
    void billingManaged_accessStateAloneDecides_aTrialThatJustEndedIsNotReadOnly_graceIsNot_readOnlyIs() throws Exception {
        long id = tenantId();
        Instant ended = Instant.now().minus(1, ChronoUnit.HOURS);
        set(id, "TRIALING", "FULL", true, ended);
        assertThat(readOnly(id)).as("the instant a trial ends the system charges, it does not restrict").isFalse();
        set(id, "PAST_DUE", "GRACE", true, ended);
        assertThat(readOnly(id)).isFalse();
        set(id, "PAST_DUE", "READ_ONLY", true, ended);
        assertThat(readOnly(id)).isTrue();
        set(id, "CANCELED", "READ_ONLY", true, ended);
        assertThat(readOnly(id)).isTrue();
    }

    @Test
    void manualTenants_keepThePreBillingTrialRule() throws Exception {
        long id = tenantId();
        set(id, "TRIALING", "FULL", false, Instant.now().minus(1, ChronoUnit.HOURS));
        assertThat(readOnly(id)).as("MANUAL: trial past its end is read-only").isTrue();
        set(id, "TRIALING", "FULL", false, Instant.now().plus(5, ChronoUnit.DAYS));
        assertThat(readOnly(id)).isFalse();
        set(id, "CANCELED", "FULL", false, null);
        assertThat(readOnly(id)).isTrue();
        set(id, "ACTIVE", "FULL", false, null);
        assertThat(readOnly(id)).isFalse();
        assertThat(entitlements.loadState(id).orElseThrow().status()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void theSourceIsMandatory_noSilentFullWhenTheBeanIsMissing_andTheCacheKeysAreV2() throws Exception {
        assertThat(context.getBeansOfType(TenantAccessStateSource.class)).hasSize(1);
        for (var ctor : EntitlementService.class.getConstructors()) {
            assertThat(ctor.getParameterTypes()).contains(TenantAccessStateSource.class).doesNotContain(org.springframework.beans.factory.ObjectProvider.class);
        }
        assertThat(EntitlementCache.PREFIX).isEqualTo("plans:v2:");
        assertThat(EntitlementCache.tenantKey(7)).isEqualTo("plans:v2:tenant:7");
        assertThat(EntitlementStore.generationKey("plans:v2:tenant:7")).isEqualTo("plans:v2:gen:tenant:7");
    }
}
