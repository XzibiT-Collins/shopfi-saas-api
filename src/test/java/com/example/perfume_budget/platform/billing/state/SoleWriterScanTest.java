package com.example.perfume_budget.platform.billing.state;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * billing.md 3.3 / AC3: {@code SubscriptionStateService} is the ONLY writer of {@code master.tenant_subscriptions} and of the
 * {@code tenants} projection columns {@code subscription_status}, {@code trial_ends_at}, {@code access_state},
 * {@code billing_managed}. The scan reads every main source and fails on a write (SQL, JPQL or entity setter) anywhere else, and
 * its own rules are proven against planted violations.
 */
class SoleWriterScanTest {

    private static final Path MAIN = Path.of("src/main/java");
    /** The only files that may contain such a write: the service and its package-private repository. */
    private static final List<String> ALLOWED = List.of("SubscriptionStateService.java", "SubscriptionRepository.java");

    static final Pattern SUBSCRIPTIONS_WRITE = Pattern.compile("(?is)(insert\\s+into|update|delete\\s+from)\\s+(master\\.)?tenant_subscriptions\\b");
    static final Pattern PROJECTION_WRITE = Pattern.compile("(?is)update\\s+(master\\.)?tenants\\b[^;\"]*\\b(subscription_status|trial_ends_at|access_state|billing_managed)\\s*=");
    static final Pattern JPQL_WRITE = Pattern.compile("(?is)update\\s+Tenant\\s+\\w+\\s+set\\b[^\"]*\\b\\w+\\.(subscriptionStatus|trialEndsAt|accessState|billingManaged)\\s*=");
    static final Pattern SETTER_WRITE = Pattern.compile("\\.(setSubscriptionStatus|setTrialEndsAt|setAccessState|setBillingManaged)\\(");

    /** SQL text can be split over concatenated literals: join them before matching. */
    static String flatten(String src) {
        return src.replaceAll("\"\\s*\\+\\s*\"", "").replaceAll("\"\\s*\\n\\s*\\+\\s*\"", "");
    }

    static List<String> violations(String name, String source) {
        List<String> out = new ArrayList<>();
        String flat = flatten(source);
        if (SUBSCRIPTIONS_WRITE.matcher(flat).find()) {
            out.add(name + " writes tenant_subscriptions");
        }
        if (PROJECTION_WRITE.matcher(flat).find() || JPQL_WRITE.matcher(flat).find()) {
            out.add(name + " writes a tenants projection column");
        }
        if (SETTER_WRITE.matcher(flat).find()) {
            out.add(name + " sets a projection property on an entity");
        }
        return out;
    }

    @Test
    void onlyTheStateServiceWritesTheSubscriptionAndTheProjection() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".java"))::iterator) {
                if (ALLOWED.contains(p.getFileName().toString())) {
                    continue;
                }
                offenders.addAll(violations(MAIN.relativize(p).toString(), Files.readString(p)));
            }
        }
        assertThat(offenders).isEmpty();
        for (String allowed : ALLOWED) {
            assertThat(Files.walk(MAIN).anyMatch(p -> p.getFileName().toString().equals(allowed))).isTrue();
        }
    }

    @Test
    void theScanRecognisesEachKindOfWrite() {
        assertThat(violations("A.java", "jdbc.update(\"UPDATE master.tenant_subscriptions SET x=1\")")).hasSize(1);
        assertThat(violations("A.java", "jdbc.update(\"INSERT INTO tenant_subscriptions (tenant_id) VALUES (1)\")")).hasSize(1);
        assertThat(violations("A.java", "jdbc.update(\"DELETE FROM master.tenant_subscriptions\")")).hasSize(1);
        assertThat(violations("A.java", "jdbc.update(\"UPDATE master.tenants SET access_state = 'FULL' WHERE id = ?\")")).hasSize(1);
        assertThat(violations("A.java", "jdbc.update(\"UPDATE master.tenants SET billing_managed = TRUE\")")).hasSize(1);
        assertThat(violations("A.java", "jdbc.update(\"UPDATE master.tenants SET updated_at = now(), \" + \"trial_ends_at = ?\")")).hasSize(1);
        assertThat(violations("A.java", "@Query(\"update Tenant t set t.subscriptionStatus = :s where t.id = :id\")")).hasSize(1);
        assertThat(violations("A.java", "tenant.setSubscriptionStatus(X);")).hasSize(1);
        assertThat(violations("A.java", "tenant.setTrialEndsAt(x);")).hasSize(1);
        // reads and unrelated writes are fine
        assertThat(violations("A.java", "jdbc.query(\"SELECT access_state FROM master.tenants\")")).isEmpty();
        assertThat(violations("A.java", "jdbc.update(\"UPDATE master.tenants SET custom_domain = ? WHERE id = ?\")")).isEmpty();
    }
}
