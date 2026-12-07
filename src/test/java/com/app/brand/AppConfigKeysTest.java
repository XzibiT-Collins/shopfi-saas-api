package com.app.brand;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BRAND-01: the brand-free configuration keys ({@code app.*}, env {@code APP_*}) are really read by the code. A key renamed
 * in a property file but not in the code (or the other way round) would silently fall back to the code default.
 */
class AppConfigKeysTest {

    private static final Pattern KEY = Pattern.compile("(?m)^(app\\.[a-z0-9.-]+)=");
    /** Pre-existing: required by the dev/prod profiles (env ADMIN_PASSWORD) but read by no code today; only renamed here. */
    private static final Set<String> UNREAD_ALLOWED = Set.of("app.admin.password");
    private static final Pattern READ = Pattern.compile("\\$\\{(app\\.[a-z0-9.-]+)[:}]");

    private static String mainSources() throws IOException {
        StringBuilder all = new StringBuilder();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                all.append(Files.readString(f)).append('\n');
            }
        }
        return all.toString();
    }

    private static Set<String> keysIn(String... files) throws IOException {
        Set<String> keys = new TreeSet<>();
        for (String f : files) {
            Matcher m = KEY.matcher(Files.readString(Path.of(f)));
            while (m.find()) {
                keys.add(m.group(1));
            }
        }
        return keys;
    }

    /** True when the code reads the key with ${key} / ${key:default}, or binds it through @ConfigurationProperties. */
    private static boolean read(String code, String key) {
        if (code.contains("${" + key + "}") || code.contains("${" + key + ":")) {
            return true;
        }
        int dot = key.lastIndexOf('.');
        return dot > 0 && code.contains("@ConfigurationProperties(prefix = \"" + key.substring(0, dot) + "\")");
    }

    @Test
    void everyAppKeyInThePropertyFilesIsReadByTheCode() throws IOException {
        String code = mainSources();
        Set<String> keys = keysIn("src/main/resources/application.properties", "src/main/resources/application-dev.properties",
                "src/main/resources/application-prod.properties", "src/test/resources/application-test.properties");
        assertThat(keys).contains("app.brand.name", "app.webhook.lock-timeout-ms", "app.orders.return-window-days",
                "app.billing.reports.statement-timeout-ms", "app.metrics.scrape-token", "app.admin.email");
        List<String> unread = new ArrayList<>();
        for (String k : keys) {
            if (!read(code, k) && !UNREAD_ALLOWED.contains(k)) {
                unread.add(k);
            }
        }
        assertThat(unread).as("app.* keys set in a property file but never read by src/main/java").isEmpty();
    }

    @Test
    void everyAppKeyTheCodeReadsWithoutADefaultIsSetInTheSharedProperties() throws IOException {
        String code = mainSources();
        Set<String> shared = keysIn("src/main/resources/application.properties");
        Set<String> perProfile = keysIn("src/main/resources/application-dev.properties", "src/main/resources/application-prod.properties");
        Matcher m = Pattern.compile("\\$\\{(app\\.[a-z0-9.-]+)}").matcher(code);
        List<String> missing = new ArrayList<>();
        while (m.find()) {
            String k = m.group(1);
            if (!shared.contains(k) && !perProfile.contains(k)) {
                missing.add(k);
            }
        }
        assertThat(missing).as("required app.* keys with no property line").isEmpty();
    }

    /** The env names of the shared properties are APP_* (the old prefix is gone; BrandGuardTest checks the word itself). */
    @Test
    void theRenamedEnvNamesAreWired() throws IOException {
        String props = Files.readString(Path.of("src/main/resources/application.properties"));
        for (String line : new String[]{
                "app.brand.name=${APP_NAME:}",
                "app.webhook.lock-timeout-ms=${APP_WEBHOOK_LOCK_TIMEOUT_MS:8000}",
                "app.webhook.settlement-deadline-ms=${APP_WEBHOOK_SETTLEMENT_DEADLINE_MS:20000}",
                "app.payments.webhook.max-concurrent-settlements=${APP_WEBHOOK_MAX_CONCURRENT_SETTLEMENTS:3}",
                "app.payments.webhook.max-concurrent-settlements-per-tenant=${APP_WEBHOOK_MAX_CONCURRENT_SETTLEMENTS_PER_TENANT:1}",
                "app.payments.webhook.permit-wait-ms=${APP_WEBHOOK_PERMIT_WAIT_MS:50}",
                "app.orders.return-window-days=${APP_ORDER_RETURN_WINDOW_DAYS:}",
                "app.billing.reports.statement-timeout-ms=${APP_BILLING_REPORTS_STATEMENT_TIMEOUT_MS:15000}"}) {
            assertThat(props).contains("\n" + line + "\n");
        }
        assertThat(READ.matcher("@Value(\"${app.x.y:1}\")").find()).isTrue();
    }
}
