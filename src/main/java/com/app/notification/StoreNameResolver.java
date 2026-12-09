package com.app.notification;

import com.app.platform.model.Tenant;
import com.app.platform.service.TenantRegistryService;
import com.app.tenancy.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * BRAND-02: the name an e-mail to a store's customers is branded with: the store's registered name
 * ({@code master.tenants.display_name}, the RECEIPT-02 {@code shopName}), falling back to the store's slug. Never the
 * platform's APP_NAME.
 *
 * <p>The tenant is always named explicitly ({@link #forTenant(String)}) or is the one bound to the worker thread
 * ({@link #forCurrentTenant()}, used by the outbox, which can only read its row with the tenant bound). The thread's
 * {@link TenantContext} display name is used only when it belongs to the same slug; otherwise (an async worker without
 * a context, an identity built without the row) the name is read from the tenant registry. No tenant at all is an
 * error: such an e-mail cannot be branded correctly and is reported as not sent instead of going out under the wrong
 * name.
 */
@Slf4j
@Component
public class StoreNameResolver {

    private final TenantRegistryService registry;

    public StoreNameResolver(TenantRegistryService registry) {
        this.registry = registry;
    }

    /** The store name of the tenant {@code slug}: its registered name, or the slug when that is blank or unreadable. */
    public String forTenant(String slug) {
        if (slug == null || slug.isBlank() || TenantContext.PLATFORM_SLUG.equals(slug)) {
            throw new IllegalStateException("A store e-mail needs the store's tenant");
        }
        String bound = TenantContext.getDisplayName();
        if (bound != null && slug.equals(TenantContext.getSlug())) {
            return bound;
        }
        try {
            return registry.findBySlug(slug).map(Tenant::getDisplayName).map(StoreNameResolver::nameOrNull).orElse(slug);
        } catch (RuntimeException e) {
            log.warn("Store name of tenant {} not readable ({}); the e-mail uses the store address", slug, e.getClass().getName());
            return slug;
        }
    }

    /** The store name of the tenant bound to this thread (the outbox worker runs with its row's tenant bound). */
    public String forCurrentTenant() {
        return forTenant(TenantContext.getSlug());
    }

    /** A given store name, or the slug when it is blank (the "find your store" e-mail already holds the tenant row). */
    public static String orSlug(String displayName, String slug) {
        String name = nameOrNull(displayName);
        if (name != null) {
            return name;
        }
        if (slug == null || slug.isBlank()) {
            throw new IllegalStateException("A store e-mail needs the store's name or tenant");
        }
        return slug;
    }

    private static String nameOrNull(String name) {
        return name == null || name.isBlank() ? null : name.strip();
    }
}
