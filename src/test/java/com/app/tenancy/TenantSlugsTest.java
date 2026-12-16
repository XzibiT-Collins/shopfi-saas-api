package com.app.tenancy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PROV-01 AC1: slug normalisation, reserved names, length and injection attempts (no database). */
class TenantSlugsTest {

    @Test
    void normalisesCaseAndWhitespace() {
        assertThat(TenantSlugs.normalize("  AcMe-Co1 ")).isEqualTo("acme-co1");
    }

    @Test
    void mapsToSchemaName() {
        assertThat(TenantSlugs.schemaNameFor("acme")).isEqualTo("tenant_acme");
        assertThat(TenantSlugs.schemaNameFor("acme-co")).isEqualTo("tenant_acme_co");
    }

    @Test
    void acceptsBoundaryLengths() {
        assertThat(TenantSlugs.normalize("abc")).isEqualTo("abc");
        assertThat(TenantSlugs.normalize("a".repeat(40))).hasSize(40);
    }

    @ParameterizedTest
    @ValueSource(strings = {"public", "master", "tenant_template", "tenant-template", "PUBLIC", " Master ", "pg_catalog",
            "pg-temp", "pg-toast", "www", "api", "admin", "platform", "template", "postgres", "information_schema",
            "tenant_acme", "console", "app", "dashboard", "static", "assets", "cdn", "mail", "www2", "CONSOLE"})
    void rejectsReservedNames(String slug) {
        assertThatThrownBy(() -> TenantSlugs.normalize(slug)).isInstanceOf(InvalidProvisioningRequestException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "x\"; DROP SCHEMA master CASCADE;--",
            "acme; DROP SCHEMA public CASCADE",
            "acme\" CASCADE; --",
            "acme' OR '1'='1",
            "acme/**/or/**/1=1",
            "acme\nDROP",
            "acme\u0000x",
            "ac me",
            "acme.evil",
            "acme$1",
            "../etc",
            "acme_co",          // underscore not allowed in slugs
            "-acme", "acme-", "ac--me",
            "аcme",        // cyrillic a
            "acmé",        // e-acute
            "ａｃｍｅ", // fullwidth
            "ab", "", "   ",
            "\u212Aiosk",    // PROV-04 AC3: Kelvin sign lowercases to ASCII 'k' ("kiosk")
            "\u0130stanbul", // dotted capital I lowercases to "i" + combining dot
    })
    void rejectsInjectionAndMalformed(String slug) {
        assertThatThrownBy(() -> TenantSlugs.normalize(slug)).isInstanceOf(InvalidProvisioningRequestException.class);
    }

    @Test
    void rejectsOverLength() {
        assertThatThrownBy(() -> TenantSlugs.normalize("a".repeat(41))).isInstanceOf(InvalidProvisioningRequestException.class);
    }

    @ParameterizedTest
    @NullSource
    void rejectsNull(String slug) {
        assertThatThrownBy(() -> TenantSlugs.normalize(slug)).isInstanceOf(InvalidProvisioningRequestException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"public", "tenant_template", "master", "pg_catalog", "tenant_x\"; drop", "tenant_ab", "Tenant_acme",
            "tenant_acme-co", "tenant_ACME"})
    void ddlGuardRejectsNonTenantSchemas(String schema) {
        assertThatThrownBy(() -> TenantSchemaMigrator.requireTenantSchema(schema)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ddlGuardAcceptsGeneratedNames() {
        assertThat(TenantSchemaMigrator.requireTenantSchema(TenantSlugs.schemaNameFor("acme-co"))).isEqualTo("tenant_acme_co");
    }

    // ---- SLUG-01: the syntax rule on its own, so the availability check can tell RESERVED from INVALID ----

    @Test
    void normalizeSyntax_normalisesLikeNormalize_butLeavesTheReservedCheckToTheCaller() {
        assertThat(TenantSlugs.normalizeSyntax("  AcMe-Co1 ")).isEqualTo("acme-co1");
        assertThat(TenantSlugs.normalizeSyntax(" ADMIN ")).isEqualTo("admin");
        assertThat(TenantSlugs.isReserved(TenantSlugs.normalizeSyntax("Tenant-X"))).isTrue();
        assertThatThrownBy(() -> TenantSlugs.normalize("admin")).isInstanceOf(InvalidProvisioningRequestException.class);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "ab", "-abc", "abc-", "a--b", "a_b", "a.b", "has space", "\u212Aelvin", "caf\u00e9"})
    void normalizeSyntax_rejectsWhatNormalizeRejectsForSyntax(String raw) {
        assertThatThrownBy(() -> TenantSlugs.normalizeSyntax(raw)).isInstanceOf(InvalidProvisioningRequestException.class);
        assertThatThrownBy(() -> TenantSlugs.normalize(raw)).isInstanceOf(InvalidProvisioningRequestException.class);
    }

    @Test
    void normalizeSyntax_rejectsOverLength() {
        assertThat(TenantSlugs.normalizeSyntax("a".repeat(40))).hasSize(40);
        assertThatThrownBy(() -> TenantSlugs.normalizeSyntax("a".repeat(41))).isInstanceOf(InvalidProvisioningRequestException.class);
    }
}
