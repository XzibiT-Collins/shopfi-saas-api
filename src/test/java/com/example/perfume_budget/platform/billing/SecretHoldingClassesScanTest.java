package com.example.perfume_budget.platform.billing;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Security S-L7 / billing.md 21 item 41: a REFLECTION scan over the compiled classes of the billing packages. Any record or class
 * that holds a secret-like value (a component or field whose name, in any camelCase / snake form, mentions decrypted, secret,
 * password, token, authorization, api key or key) must declare its OWN {@code toString} (a record's generated one prints every
 * component), and where it can be constructed the test fills the secret-like String components with markers and proves that the
 * output carries none of them. Source text, comments, annotations and naming style cannot fool it.
 */
class SecretHoldingClassesScanTest {

    private static final Pattern SECRETISH = Pattern.compile("(?i)(decrypt|secret|passw|token|authoriz|api_?key|key|signature|fingerprint|hmac)");
    /** Components that are identifiers or public values, never secrets (each with its reason). */
    private static final Map<String, String> NOT_SECRET = Map.ofEntries(
            Map.entry("DedupeKey", "static helper, no instance state"),
            Map.entry("ReconciliationService$Run", "run counters"),
            Map.entry("SettlementDecision$Result", "an event type and a flag reason code"));
    private static final Set<String> IDENTIFIER_COMPONENTS = Set.of("refundKey", "dedupeKey", "publicKey", "publicLast4", "secretLast4",
            "keyVersion", "secretKeyVersion", "idempotencyKey", "findingKey", "authorizationUrl", "authorizationReference", "publicKeyLast4", "secretKeyLast4");

    private static List<Class<?>> classes() throws Exception {
        Path root = Path.of("target/classes");
        String pkg = "com/example/perfume_budget/platform/billing";
        List<Class<?>> out = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root.resolve(pkg))) {
            for (Path f : (Iterable<Path>) files.filter(x -> x.toString().endsWith(".class"))::iterator) {
                String name = root.relativize(f).toString().replace('/', '.').replaceAll("\\.class$", "");
                out.add(Class.forName(name, false, SecretHoldingClassesScanTest.class.getClassLoader()));
            }
        }
        return out;
    }

    private static boolean declaresToString(Class<?> c) {
        try {
            c.getDeclaredMethod("toString");
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static boolean secretish(String name) {
        return !IDENTIFIER_COMPONENTS.contains(name) && SECRETISH.matcher(name).find();
    }

    private static boolean valueLike(Class<?> type) {
        return type == String.class || type == byte[].class || type == char[].class || type == Optional.class || Map.class.isAssignableFrom(type)
                || java.util.Collection.class.isAssignableFrom(type) || type == Object.class;
    }

    static List<String> offenders(List<Class<?>> classes) {
        List<String> out = new ArrayList<>();
        for (Class<?> c : classes) {
            if (c.isInterface() || c.isEnum() || c.isAnnotation() || c.isSynthetic() || NOT_SECRET.containsKey(c.getSimpleName())) {
                continue;
            }
            boolean holds;
            List<String> names = new ArrayList<>();
            if (c.isRecord()) {
                for (RecordComponent rc : c.getRecordComponents()) {
                    if (valueLike(rc.getType()) && secretish(rc.getName())) {
                        names.add(rc.getName());
                    }
                }
            } else {
                for (Field f : c.getDeclaredFields()) {
                    if (!f.isSynthetic() && !Modifier.isStatic(f.getModifiers()) && valueLike(f.getType()) && secretish(f.getName())
                            && !f.getType().equals(Object.class)) {
                        names.add(f.getName());
                    }
                }
            }
            holds = !names.isEmpty();
            if (holds && !declaresToString(c)) {
                out.add(c.getName() + " holds " + names + " and has no own toString");
            } else if (holds && c.isRecord()) {
                String leak = leaks(c, names);
                if (leak != null) {
                    out.add(c.getName() + " toString prints " + leak);
                }
            }
        }
        return out;
    }

    /** Builds a record with markers in its secret-like String components and returns the marker that toString prints, or null. */
    private static String leaks(Class<?> c, List<String> secretNames) {
        try {
            RecordComponent[] rcs = c.getRecordComponents();
            Class<?>[] types = Arrays.stream(rcs).map(RecordComponent::getType).toArray(Class<?>[]::new);
            Constructor<?> ctor = c.getDeclaredConstructor(types);
            ctor.setAccessible(true);
            Object[] args = new Object[rcs.length];
            List<String> markers = new ArrayList<>();
            for (int i = 0; i < rcs.length; i++) {
                Class<?> t = rcs[i].getType();
                if (t == String.class) {
                    args[i] = "MARK_" + rcs[i].getName() + "_X7";
                    if (secretNames.contains(rcs[i].getName())) {
                        markers.add((String) args[i]);
                    }
                } else if (t == boolean.class) {
                    args[i] = false;
                } else if (t.isPrimitive()) {
                    args[i] = t == long.class ? (Object) 0L : t == int.class ? (Object) 0 : t == double.class ? (Object) 0d : t == short.class ? (Object) (short) 0
                            : t == byte.class ? (Object) (byte) 0 : t == char.class ? (Object) 'a' : (Object) 0f;
                } else if (t == Map.class) {
                    args[i] = secretNames.contains(rcs[i].getName()) ? Map.of("k", "MARK_" + rcs[i].getName() + "_X7") : Map.of();
                    if (secretNames.contains(rcs[i].getName())) {
                        markers.add("MARK_" + rcs[i].getName() + "_X7");
                    }
                } else if (t == java.util.List.class) {
                    args[i] = List.of();
                } else if (t == Set.class) {
                    args[i] = Set.of();
                } else if (t == Optional.class) {
                    args[i] = Optional.empty();
                } else if (t == java.time.Instant.class) {
                    args[i] = java.time.Instant.EPOCH;
                } else if (t.isEnum()) {
                    args[i] = t.getEnumConstants()[0];
                } else {
                    args[i] = null;
                }
            }
            String text = String.valueOf(ctor.newInstance(args));
            return markers.stream().filter(text::contains).findFirst().orElse(null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null; // not constructible with plain values: the presence of an own toString is what is enforced
        }
    }

    @Test
    void everyRecordOrClassHoldingASecretLikeValueDeclaresAToStringThatDoesNotPrintIt() throws Exception {
        assertThat(offenders(classes())).isEmpty();
        assertThat(classes()).as("the scan sees the billing classes").hasSizeGreaterThan(100);
    }

    record LeakyDefault(String decryptedSecret) {
    }

    record LeakyAnnotated(@com.fasterxml.jackson.annotation.JsonProperty("k") String id, String signingSecret, String accessToken) {
    }

    record Leaking(String password) {
        @Override
        public String toString() {
            return "Leaking[" + password + "]"; // a toString that prints the value
        }
    }

    record Redacting(String authorizationCode) {
        @Override
        public String toString() {
            return "Redacting[**]";
        }
    }

    static class HoldsSecret {
        private String apiKey = "x";
    }

    @Test
    void theScanRecognisesGeneratedToString_camelCase_annotations_aLeakingToString_andPlainClasses() {
        assertThat(offenders(List.of(LeakyDefault.class))).hasSize(1);
        assertThat(offenders(List.of(LeakyAnnotated.class))).hasSize(1);
        assertThat(offenders(List.of(Leaking.class))).hasSize(1);
        assertThat(offenders(List.of(HoldsSecret.class))).hasSize(1);
        assertThat(offenders(List.of(Redacting.class))).isEmpty();
    }
}
