package com.app.theme;

import com.app.repository.CategoryRepository;
import com.app.repository.ProductRepository;
import com.app.tenancy.TenantContext;
import com.app.tenancy.TenantIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** BRAND-01: the Cloudinary folder of the branding images is configuration (storage.cloudinary.folder), not a product name. */
class CloudinaryFolderConfigTest {

    private static final String UP = "https://res.cloudinary.com/demo-cloud/image/upload/";

    private static ThemeValidator validator(String folder) {
        return new ThemeValidator(new ObjectMapper(), mock(ProductRepository.class), mock(CategoryRepository.class), "demo-cloud", folder);
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void uploadsGoToTheConfiguredFolder() {
        TenantContext.set(TenantIdentity.tenant("acme", "tenant_acme"));
        assertThat(new BrandingUploadService(new FakeBrandingStorage("demo-cloud"), "northwind").brandingFolder())
                .isEqualTo("northwind/acme/branding");
    }

    @Test
    void onlyTheConfiguredFolderIsOwned() {
        ThemeValidator v = validator("northwind");
        assertThat(v.ownedByTenant(UP + "v1/northwind/acme/branding/logo.png", "acme")).isTrue();
        assertThat(v.ownedByTenant(UP + "v1/stores/acme/branding/logo.png", "acme")).isFalse();
        assertThat(validator("stores").ownedByTenant(UP + "v1/northwind/acme/branding/logo.png", "acme")).isFalse();
        assertThat(v.placeholderUrl("acme", "logo")).isEqualTo(UP + "northwind/acme/branding/logo.png");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "Stores", "fl_attachment", "a/b", "-x", "a.b", "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"})
    void anInvalidFolderStopsStartup(String bad) {
        assertThatThrownBy(() -> new BrandingUploadService(new FakeBrandingStorage("demo-cloud"), bad))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("CLOUDINARY_FOLDER");
        assertThatThrownBy(() -> validator(bad)).isInstanceOf(IllegalStateException.class).hasMessageContaining("CLOUDINARY_FOLDER");
        assertThatThrownBy(() -> validator(null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theShippedDefaultIsBrandFreeAndOverridable() throws Exception {
        assertThat(Files.readString(Path.of("src/main/resources/application.properties")))
                .contains("\nstorage.cloudinary.folder=${CLOUDINARY_FOLDER:stores}\n");
        assertThat(BrandingUploadService.requireFolder("shop-1")).isEqualTo("shop-1");
    }
}
