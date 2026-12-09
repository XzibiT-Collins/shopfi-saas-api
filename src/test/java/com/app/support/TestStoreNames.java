package com.app.support;

import com.app.notification.StoreNameResolver;
import com.app.platform.model.Tenant;
import com.app.platform.service.TenantRegistryService;

import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/** BRAND-02: a {@link StoreNameResolver} over a fixed registry (slug -> registered store name). */
public final class TestStoreNames {

    private TestStoreNames() {
    }

    public static StoreNameResolver resolver(Map<String, String> namesBySlug) {
        TenantRegistryService registry = mock(TenantRegistryService.class);
        lenient().when(registry.findBySlug(anyString())).thenAnswer(inv -> {
            String slug = inv.getArgument(0);
            return namesBySlug.containsKey(slug)
                    ? Optional.of(Tenant.builder().slug(slug).displayName(namesBySlug.get(slug)).build())
                    : Optional.empty();
        });
        return new StoreNameResolver(registry);
    }

    /** Every tenant is called "Test Store". */
    public static StoreNameResolver any() {
        TenantRegistryService registry = mock(TenantRegistryService.class);
        lenient().when(registry.findBySlug(anyString())).thenAnswer(inv ->
                Optional.of(Tenant.builder().slug(inv.getArgument(0)).displayName("Test Store").build()));
        return new StoreNameResolver(registry);
    }
}
