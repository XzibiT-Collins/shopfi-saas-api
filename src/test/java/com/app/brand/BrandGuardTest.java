package com.app.brand;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BRAND-01 gate: no retired product name anywhere in the repository (scripts/check-no-brand.sh, run by the normal test suite).
 * The retired names are stored Base64-encoded so this list does not trip the guard itself.
 */
class BrandGuardTest {

    /** The retired names: the placeholder product name, the original project name, the original shop name. */
    static final List<String> RETIRED = List.of("c2hvcGZp", "cGVyZnVtZQ==", "T25lIFRpbWUgRXNzZW50aWFscw==").stream()
            .map(b -> new String(Base64.getDecoder().decode(b), StandardCharsets.UTF_8)).toList();

    record Result(int exit, String out) {
    }

    static Result run(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("sh", dir.resolve("scripts/check-no-brand.sh").toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Result(p.exitValue(), out);
    }

    @Test
    void noRetiredNameInAnyTrackedFile() throws Exception {
        for (String name : RETIRED) {
            Result r = run(Path.of("").toAbsolutePath(), name);
            assertThat(r.exit()).as(r.out()).isZero();
            assertThat(r.out()).startsWith("OK: '" + name + "' not found");
        }
    }

    @Test
    void theGuardFindsPlantedNames_caseInsensitive_asSubstring_inPaths_andSkipsOnlyLockFilesAndAppliedMigrations(@TempDir Path repo)
            throws Exception {
        Files.createDirectories(repo.resolve("scripts"));
        Files.copy(Path.of("scripts/check-no-brand.sh"), repo.resolve("scripts/check-no-brand.sh"));
        git(repo, "init", "-q");
        write(repo, "clean.txt", "nothing here");
        write(repo, "package-lock.json", "\"zorbix\": 1");
        write(repo, "src/main/resources/db/migrations/master/V65__old.sql", "-- zorbix comment in an applied migration");
        write(repo, "src/main/resources/db/migrations/tenant/V51__old.sql", "-- ZORBIX");
        git(repo, "add", "-A");
        assertThat(run(repo, "zorbix").exit()).as("lock file and applied migrations are excluded").isZero();

        write(repo, "src/main/resources/db/migrations/master/V66__new.sql", "-- zorbix");
        git(repo, "add", "-A");
        Result newMigration = run(repo, "zorbix");
        assertThat(newMigration.exit()).isEqualTo(1);
        assertThat(newMigration.out()).contains("V66__new.sql:1:");

        git(repo, "rm", "-q", "--cached", "src/main/resources/db/migrations/master/V66__new.sql");
        write(repo, "web/Chrome.tsx", "export const MyZorBixChrome = 1;");
        git(repo, "add", "-A");
        Result substring = run(repo, "zorbix");
        assertThat(substring.exit()).isEqualTo(1);
        assertThat(substring.out()).contains("web/Chrome.tsx:1:export const MyZorBixChrome");

        git(repo, "rm", "-q", "--cached", "web/Chrome.tsx");
        write(repo, "docs/zorbix-logo.txt", "x");
        git(repo, "add", "docs/zorbix-logo.txt");
        Result path = run(repo, "zorbix");
        assertThat(path.exit()).isEqualTo(1);
        assertThat(path.out()).contains("path: docs/zorbix-logo.txt");

        Result multiWord = run(repo, "nothing HERE");
        assertThat(multiWord.exit()).isEqualTo(1);
        assertThat(multiWord.out()).contains("clean.txt:1:");
        assertThat(run(repo).exit()).as("no name = usage error").isEqualTo(2);
    }

    private static void write(Path repo, String rel, String text) throws IOException {
        Path f = repo.resolve(rel);
        Files.createDirectories(f.getParent() == null ? repo : f.getParent());
        Files.writeString(f, text);
    }

    private static void git(Path repo, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.email=t@example.test", "-c", "user.name=t"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
    }
}
