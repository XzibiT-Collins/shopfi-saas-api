package com.example.perfume_budget.platform.billing.lock;

import com.example.perfume_budget.security.cors.RequestPaths;
import com.example.perfume_budget.tenancy.TenantContext;
import com.example.perfume_budget.tenancy.TenantIdentity;
import com.example.perfume_budget.tenancy.TenantScope;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * PLAN-07a (billing.md 7.13.2): the server-side "awaiting first payment" lock. Runs for every handler AFTER the security filter
 * chain (tenant resolution 400/404/423, authentication 401 and the URL role rules 403 come first) and BEFORE the controller, so no
 * service of a locked store runs for its staff: a request of an ADMIN or FRONT_DESK of a store whose access is LOCKED is answered
 * {@code 402 FIRST_PAYMENT_REQUIRED} unless {@link StoreLockPaths} exempts it (whatever the billing mode or the health of our
 * Paystack keys: an unpaid store is always locked, PLAN-08c). Customers and anonymous callers (the storefront) are
 * never affected; platform-scope requests never carry a tenant. The tenant is TenantContext's only.
 */
@Component
public class StoreLockInterceptor implements HandlerInterceptor {

    private final StoreLock lock;

    public StoreLockInterceptor(StoreLock lock) {
        this.lock = lock;
    }

    @Override
    public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull Object handler) {
        if (!(handler instanceof HandlerMethod)) {
            return true; // static resources, the error page
        }
        TenantIdentity id = TenantContext.get();
        if (id == null || id.scope() != TenantScope.TENANT || id.slug() == null) {
            return true;
        }
        if (!staff(SecurityContextHolder.getContext().getAuthentication())) {
            return true;
        }
        // the decoded path within the application (percent-decoded, ';' content, duplicate slashes and dot segments removed): the
        // path the router resolves, never the raw URI (RequestPaths; PLAN-07a review L1)
        if (StoreLockPaths.exempt(request.getMethod(), RequestPaths.decoded(request))) {
            return true;
        }
        if (lock.enforcedForCurrentTenant()) {
            throw StoreLock.refusal();
        }
        return true;
    }

    /** ADMIN or FRONT_DESK of the store (the tenant's staff); a CUSTOMER or an anonymous caller is never locked out. */
    static boolean staff(Authentication auth) {
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()) {
            return false;
        }
        for (GrantedAuthority a : auth.getAuthorities()) {
            String r = a.getAuthority();
            if ("ROLE_ADMIN".equals(r) || "ROLE_FRONT_DESK".equals(r)) {
                return true;
            }
        }
        return false;
    }
}
