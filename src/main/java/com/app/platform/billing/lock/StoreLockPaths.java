package com.app.platform.billing.lock;

import java.util.List;
import java.util.Set;

/**
 * PLAN-07a (billing.md 7.13.2): the tenant routes a member of staff of a store AWAITING_PAYMENT (access LOCKED) may still call.
 * Everything else a staff member (ADMIN or FRONT_DESK) calls on the store's host is {@code 402 FIRST_PAYMENT_REQUIRED}.
 * <ul>
 *   <li>to pay and see what is owed: {@code /api/v1/admin/billing/**} (summary, card, first payment, history, documents) and
 *       {@code GET /api/v1/admin/subscription};</li>
 *   <li>to sign in and out and read their own account: {@code /api/v1/auth/**} (login, OTP, refresh, logout, {@code /me},
 *       password reset and change);</li>
 *   <li>the anonymous storefront reads (exactly the {@code permitAll} tenant routes of {@code SecurityConfig}): a staff cookie sent
 *       while browsing the shop never turns a public read into a 402. The storefront behaves like a read-only store (no new work).</li>
 * </ul>
 * The caller passes the DECODED path within the application ({@code RequestPaths.decoded}: percent-decoded, without the context
 * path, the query string, {@code ;} content, duplicate slashes and dot segments), the same path the router resolves, so an encoded
 * path can never be exempt as one route and routed to another. Comparison here is exact.
 */
public final class StoreLockPaths {

    /** Prefixes exempt for every method. */
    static final List<String> PREFIXES = List.of("/api/v1/admin/billing", "/api/v1/auth");

    /** Exact paths exempt for GET and HEAD only. */
    static final Set<String> READS = Set.of("/api/v1/admin/subscription", "/api/v1/theme", "/api/v1/category/all",
            "/api/v1/product/featured", "/api/v1/product/listing", "/api/v1/product/search", "/api/v1/product/by-ids",
            "/api/v1/storefront/seo", "/api/v1/storefront/sitemap/products", "/api/v1/storefront/sitemap/categories");

    private static final String PRODUCT = "/api/v1/product/";

    private StoreLockPaths() {
    }

    /** True when a staff request to {@code path} with {@code method} is answered while the store is LOCKED. */
    public static boolean exempt(String method, String path) {
        if (path == null) {
            return false;
        }
        for (String p : PREFIXES) {
            if (path.equals(p) || path.startsWith(p + "/")) {
                return true;
            }
        }
        boolean read = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        if (read && READS.contains(path)) {
            return true;
        }
        if (path.startsWith(PRODUCT)) {
            String rest = path.substring(PRODUCT.length());
            if (read && !rest.isEmpty() && rest.indexOf('/') < 0) {
                return true; // GET /api/v1/product/{slug}: the public product page (SecurityConfig "/api/v1/product/*")
            }
            if ("POST".equalsIgnoreCase(method) && rest.endsWith("/view") && rest.indexOf('/') == rest.length() - "/view".length()
                    && rest.indexOf('/') > 0) {
                return true; // POST /api/v1/product/{slug}/view: the public view beacon
            }
        }
        return false;
    }
}
