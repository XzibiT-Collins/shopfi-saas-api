package com.app.theme;

import com.app.entitlement.EntitlementService;
import com.app.platform.plan.PlanFeature;
import com.app.repository.CategoryRepository;
import com.app.repository.ProductRepository;
import com.app.tenancy.TenantContext;
import com.app.tenancy.TenantIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

import static com.app.theme.ThemeTestDocs.MAPPER;
import static com.app.theme.ThemeTestDocs.defaults;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * FAVICON-01: the optional {@code assets.favicon} (upload checks, URL ownership, canonical form, legacy read, plan gate, the
 * upload-and-swap flow and cleanup). Pure units: fake Cloudinary, mocked store, no Spring.
 */
class FaviconThemeTest {

    static final String CLOUD = "demo-cloud";
    static final String OLD_FAVICON = "https://res.cloudinary.com/demo-cloud/image/upload/v1/stores/acme/branding/favicon-0123456789abcdef.png";

    FakeBrandingStorage storage = new FakeBrandingStorage(CLOUD);
    BrandingUploadService uploads = new BrandingUploadService(storage, "stores");
    ThemeStore store = mock(ThemeStore.class);
    ProductRepository products = mock(ProductRepository.class);
    CategoryRepository categories = mock(CategoryRepository.class);
    ThemeCatalog catalog = new ThemeCatalog(MAPPER);
    ThemeCanonicalizer canon = new ThemeCanonicalizer(catalog, MAPPER);
    ThemeValidator validator;
    ThemeServiceImpl service;

    @BeforeEach
    void setUp() {
        when(products.findExistingIds(anyCollection())).thenAnswer(i -> new java.util.ArrayList<>((java.util.Collection<Long>) i.getArgument(0)));
        when(categories.findExistingIds(anyCollection())).thenAnswer(i -> new java.util.ArrayList<>((java.util.Collection<Long>) i.getArgument(0)));
        validator = new ThemeValidator(MAPPER, products, categories, CLOUD, "stores");
        service = new ThemeServiceImpl(store, validator, uploads, new ConcurrentMapCacheManager(), MAPPER, canon, mock(ThemePlanGate.class));
        TenantContext.set(TenantIdentity.tenant("acme", "tenant_acme"));
        when(store.defaultDocument()).thenReturn(defaults());
        when(store.read()).thenReturn(new ThemeSnapshot(defaults().toString(), 1));
        when(store.save(any(), any(), any(), any())).thenAnswer(i -> new ThemeSnapshot(i.getArgument(0).toString(), 2));
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private static BrandingFile png(int w, int h) {
        return new BrandingFile(FakeBrandingStorage.png(w, h), "image/png", "icon.png");
    }

    private static void expectCode(Runnable r, String path, String code) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(ThemeValidationException.class, e -> {
            assertThat(e.getErrors().get(0).path()).isEqualTo(path);
            assertThat(e.getErrors().get(0).code()).isEqualTo(code);
        });
    }

    private static ThemeUploads favicon(BrandingFile f) {
        return new ThemeUploads(null, null, Map.of(), f);
    }

    // ------------------------------------------------------------------ upload checks

    @Test
    void uploadAcceptsSquarePngJpegWebp_storedUnderAFreshFaviconId() {
        String url = uploads.upload(BrandingUploadService.Kind.FAVICON, null, png(512, 512)).url();
        uploads.upload(BrandingUploadService.Kind.FAVICON, null, new BrandingFile(FakeBrandingStorage.jpeg(64, 64), "image/jpeg", "x"));
        uploads.upload(BrandingUploadService.Kind.FAVICON, null, new BrandingFile(FakeBrandingStorage.webpLossy(180, 180), "image/webp", "x"));
        assertThat(storage.uploads).hasSize(3).allMatch(k -> k.matches("stores/acme/branding/favicon-[0-9a-f]{16}"));
        assertThat(validator.ownedByTenant(url, "acme")).isTrue();
        assertThat(validator.ownedByTenant(url, "bravo")).as("another tenant's folder").isFalse();
    }

    @Test
    void svgAndSpoofedTypesAreRejected() {
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".getBytes();
        expectCode(() -> uploads.upload(BrandingUploadService.Kind.FAVICON, null, new BrandingFile(svg, "image/svg+xml", "f.svg")),
                "favicon", "FILE_TYPE_NOT_ALLOWED");
        expectCode(() -> uploads.upload(BrandingUploadService.Kind.FAVICON, null, new BrandingFile(FakeBrandingStorage.png(64, 64), "image/jpeg", "f")),
                "favicon", "FILE_TYPE_NOT_ALLOWED");
        // an .ico file (not in the allow-list) is refused by its bytes
        byte[] ico = {0, 0, 1, 0, 1, 0, 16, 16, 0, 0, 1, 0, 32, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        expectCode(() -> uploads.upload(BrandingUploadService.Kind.FAVICON, null, new BrandingFile(ico, "image/x-icon", "f.ico")),
                "favicon", "FILE_TYPE_NOT_ALLOWED");
        assertThat(storage.uploads).isEmpty();
    }

    @Test
    void sizeLimitIsOneMegabyte() {
        byte[] atLimit = Arrays.copyOf(FakeBrandingStorage.png(64, 64), (int) BrandingUploadService.FAVICON_MAX_BYTES);
        uploads.upload(BrandingUploadService.Kind.FAVICON, null, new BrandingFile(atLimit, "image/png", "f"));
        byte[] over = Arrays.copyOf(FakeBrandingStorage.png(64, 64), (int) BrandingUploadService.FAVICON_MAX_BYTES + 1);
        assertThatThrownBy(() -> uploads.upload(BrandingUploadService.Kind.FAVICON, null, new BrandingFile(over, "image/png", "f")))
                .isInstanceOf(PayloadTooLargeException.class);
        // the logo keeps its own 2 MB limit
        uploads.upload(BrandingUploadService.Kind.LOGO, null, new BrandingFile(over, "image/png", "f"));
    }

    @Test
    void mustBeAtLeast48PxAndSquareWithinTenPercent() {
        expectCode(() -> uploads.validate(BrandingUploadService.Kind.FAVICON, png(47, 47), "favicon"), "favicon", "OUT_OF_RANGE");
        expectCode(() -> uploads.validate(BrandingUploadService.Kind.FAVICON, png(47, 48), "favicon"), "favicon", "OUT_OF_RANGE");
        uploads.validate(BrandingUploadService.Kind.FAVICON, png(48, 48), "favicon");
        uploads.validate(BrandingUploadService.Kind.FAVICON, png(110, 100), "favicon"); // exactly 10% longer
        uploads.validate(BrandingUploadService.Kind.FAVICON, png(100, 110), "favicon");
        expectCode(() -> uploads.validate(BrandingUploadService.Kind.FAVICON, png(111, 100), "favicon"), "favicon", "OUT_OF_RANGE");
        expectCode(() -> uploads.validate(BrandingUploadService.Kind.FAVICON, png(400, 100), "favicon"), "favicon", "OUT_OF_RANGE");
        expectCode(() -> uploads.validate(BrandingUploadService.Kind.FAVICON, png(4097, 4097), "favicon"), "favicon", "OUT_OF_RANGE");
        uploads.validate(BrandingUploadService.Kind.FAVICON, png(4096, 4096), "favicon");
        // the logo is not held to the favicon's shape rules
        uploads.validate(BrandingUploadService.Kind.LOGO, png(400, 20), "logo");
    }

    // ------------------------------------------------------------------ schema + ownership

    @Test
    void schemaAcceptsNullOrUrlOnly_andOwnershipIsChecked() {
        ObjectNode d = defaults();
        assertThat(validator.validateStructure(d)).as("a document without the key").isEmpty();
        d.with("assets").putNull("favicon");
        assertThat(validator.validateStructure(d)).isEmpty();
        d.with("assets").putObject("favicon").put("url", OLD_FAVICON);
        assertThat(validator.validate(d, "acme", Set.of())).isEmpty();
        assertThat(validator.validate(d, "bravo", Set.of()))
                .anyMatch(e -> e.path().equals("assets.favicon.url") && e.code().equals("ASSET_URL_NOT_OWNED"));
        assertThat(validator.validate(d, "bravo", Set.of(OLD_FAVICON))).as("the stored value is always acceptable").isEmpty();

        ((ObjectNode) d.at("/assets/favicon")).put("alt", "x");
        assertThat(validator.validateStructure(d)).as("no alt on a favicon").isNotEmpty();
        for (String bad : new String[]{
                "https://evil.example/favicon.png",
                "https://res.cloudinary.com/demo-cloud/image/upload/c_fill,w_32/stores/acme/branding/favicon.png",
                "https://res.cloudinary.com/demo-cloud/image/upload/stores/acme/branding/favicon.svg",
                "https://res.cloudinary.com/demo-cloud/image/upload/stores/acme/branding/favicon.ico"}) {
            d.with("assets").putObject("favicon").put("url", bad);
            assertThat(validator.validate(d, "acme", Set.of())).as(bad).isNotEmpty();
        }
        d.with("assets").put("favicon", "https://res.cloudinary.com/x.png");
        assertThat(validator.validateStructure(d)).isNotEmpty();
    }

    // ------------------------------------------------------------------ canonical form + legacy read

    @Test
    void canonicalForm_sentReplaces_nullRemoves_absentKeepsTheStoredValue() {
        ObjectNode stored = defaults();
        stored.with("assets").putObject("favicon").put("url", OLD_FAVICON);
        ObjectNode current = canon.resolveStored(stored, defaults());

        ObjectNode absent = defaults(); // an old client: assets without the key
        assertThat(canon.canonicalize(absent, current).document().at("/assets/favicon/url").asText()).isEqualTo(OLD_FAVICON);

        ObjectNode removed = defaults();
        removed.with("assets").putNull("favicon");
        assertThat(canon.canonicalize(removed, current).document().at("/assets/favicon").isNull()).isTrue();

        ObjectNode other = defaults();
        String newer = OLD_FAVICON.replace("0123456789abcdef", "fedcba9876543210");
        other.with("assets").putObject("favicon").put("url", newer);
        assertThat(canon.canonicalize(other, current).document().at("/assets/favicon/url").asText()).isEqualTo(newer);

        ObjectNode none = canon.canonicalize(defaults(), canon.resolveStored(defaults(), defaults())).document();
        assertThat(none.at("/assets/favicon").isNull()).as("always present, null when there is none").isTrue();
    }

    @Test
    void legacyStoredDocumentsReadAsFaviconNull_withoutBreakingTheDefaultResolution() {
        ObjectNode resolvedDefault = canon.resolveStored(defaults(), defaults());
        assertThat(resolvedDefault.get("themeId").asText()).isEqualTo(ThemeCatalog.DEFAULT_ID);
        assertThat(resolvedDefault.at("/assets/favicon").isNull()).isTrue();
        assertThat(resolvedDefault.at("/assets").has("favicon")).isTrue();

        ObjectNode legacy = canon.resolveStored(ThemeTestDocs.acme(), defaults());
        assertThat(legacy.at("/assets/favicon").isNull()).isTrue();

        ObjectNode withId = defaults().put("themeId", "ocean");
        withId.with("assets").putObject("favicon").put("url", OLD_FAVICON);
        assertThat(canon.resolveStored(withId, defaults()).at("/assets/favicon/url").asText()).isEqualTo(OLD_FAVICON);
    }

    @Test
    void adjustKeepsTheFaviconPart() {
        BrandingFile f = png(64, 64);
        assertThat(canon.adjust(favicon(f), null).favicon()).isSameAs(f);
        assertThat(favicon(f).isEmpty()).isFalse();
        assertThat(new ThemeUploads(null, null, Map.of()).isEmpty()).isTrue();
    }

    // ------------------------------------------------------------------ plan gate

    @Test
    void planGate_faviconUploadOrChangeIsGated_unchangedResendIsNot() {
        EntitlementService entitlements = mock(EntitlementService.class);
        ThemePlanGate gate = new ThemePlanGate(catalog, canon, entitlements);
        ObjectNode stored = defaults().put("themeId", ThemeCatalog.DEFAULT_ID);
        stored.set("tokens", catalog.tokens(ThemeCatalog.DEFAULT_ID));
        stored.with("assets").putObject("favicon").put("url", OLD_FAVICON);
        ObjectNode current = canon.resolveStored(stored, defaults());

        assertThat(gate.changes(canon.canonicalize(current.deepCopy(), current).document(), current)).as("verbatim resend").isFalse();
        ObjectNode omitted = current.deepCopy();
        ((ObjectNode) omitted.get("assets")).remove("favicon");
        assertThat(gate.changes(canon.canonicalize(omitted, current).document(), current)).as("old client, key omitted").isFalse();
        ObjectNode removed = current.deepCopy();
        removed.with("assets").putNull("favicon");
        assertThat(gate.changes(canon.canonicalize(removed, current).document(), current)).as("removing the favicon").isTrue();

        gate.check(canon.canonicalize(current.deepCopy(), current).document(), current, false);
        verify(entitlements, never()).requireWrite(PlanFeature.THEME_ADVANCED);
        gate.check(canon.canonicalize(current.deepCopy(), current).document(), current, !favicon(png(64, 64)).isEmpty());
        verify(entitlements).requireWrite(PlanFeature.THEME_ADVANCED);
    }

    // ------------------------------------------------------------------ service flow

    @Test
    void uploadSwapsInTheSecureUrl_withoutAltText() {
        ThemeSnapshot saved = service.updateTheme(defaults(), 1L, favicon(png(64, 64)), "admin");
        assertThat(storage.uploads).singleElement().asString().matches("stores/acme/branding/favicon-[0-9a-f]{16}");
        JsonNode fav = saved.theme().at("/assets/favicon");
        assertThat(fav.get("url").asText())
                .matches("https://res\\.cloudinary\\.com/demo-cloud/image/upload/v1/stores/acme/branding/favicon-[0-9a-f]{16}\\.png");
        assertThat(fav.size()).as("only the url").isEqualTo(1);
        assertThat(saved.theme().at("/assets/logo").isNull()).as("the logo is untouched").isTrue();
    }

    @Test
    void uploadWorksWhenTheSubmittedFaviconIsAnEmptyObjectOrTheOldValue() {
        ObjectNode d = defaults();
        d.with("assets").putObject("favicon");
        assertThat(service.updateTheme(d, null, favicon(png(64, 64)), "a").theme().at("/assets/favicon/url").asText()).contains("/favicon-");
        ObjectNode e = defaults();
        e.with("assets").putObject("favicon").put("url", OLD_FAVICON);
        assertThat(service.updateTheme(e, null, favicon(png(64, 64)), "a").theme().at("/assets/favicon/url").asText())
                .contains("/favicon-").isNotEqualTo(OLD_FAVICON);
    }

    @Test
    void badFaviconNeverReachesCloudinaryOrTheDatabase() {
        assertThatThrownBy(() -> service.updateTheme(defaults(), null, favicon(png(300, 100)), "a"))
                .isInstanceOfSatisfying(ThemeValidationException.class,
                        e -> assertThat(e.getErrors()).anyMatch(x -> x.path().equals("favicon") && x.code().equals("OUT_OF_RANGE")));
        assertThat(storage.uploads).isEmpty();
        verify(store, never()).save(any(), any(), any(), any());
    }

    @Test
    void replacingOrRemovingTheFaviconDeletesTheOldAssetAfterSave_omittingItKeepsIt() {
        ObjectNode stored = defaults();
        stored.with("assets").putObject("favicon").put("url", OLD_FAVICON);
        when(store.read()).thenReturn(new ThemeSnapshot(stored.toString(), 3));

        service.updateTheme(defaults(), 3L, ThemeUploads.NONE, "a"); // key omitted: kept
        assertThat(storage.deletes).isEmpty();

        ObjectNode removed = defaults();
        removed.with("assets").putNull("favicon");
        service.updateTheme(removed, 3L, ThemeUploads.NONE, "a");
        assertThat(storage.deletes).containsExactly("stores/acme/branding/favicon-0123456789abcdef");

        storage.deletes.clear();
        service.updateTheme(defaults(), 3L, favicon(png(64, 64)), "a");
        assertThat(storage.deletes).containsExactly("stores/acme/branding/favicon-0123456789abcdef");
    }

    @Test
    void aForeignFaviconUrlIsRefused() {
        ObjectNode d = defaults();
        d.with("assets").putObject("favicon").put("url", OLD_FAVICON.replace("/acme/", "/bravo/"));
        assertThatThrownBy(() -> service.updateTheme(d, null, ThemeUploads.NONE, "a"))
                .isInstanceOfSatisfying(ThemeValidationException.class,
                        e -> assertThat(e.getErrors()).anyMatch(x -> x.path().equals("assets.favicon.url") && x.code().equals("ASSET_URL_NOT_OWNED")));
        verify(store, never()).save(any(), any(), any(), any());
    }
}
