package com.app.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Date;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * LOGIN-RL-01: the "known browser" cookie of the tenant login (the platform console's LAUNCH-01 device cookie, per store).
 *
 * <p>A signed token naming the tenant, the normalised email, a random device id and a keyed digest of the account's CURRENT
 * password hash ({@code cb}). It is never an auth credential: it is signed with its OWN key (HMAC-derived from the server
 * secret under {@value #KEY_LABEL}), so it never verifies as a tenant or platform JWT and no tenant/platform token verifies
 * here; it carries no role. The {@code cb} digest uses a second derived key ({@value #CREDENTIAL_LABEL}), so it reveals
 * nothing about the hash without the server key, and a password change (self-service, reset, or an admin setting a staff
 * password) makes every cookie issued before it count as none.
 *
 * <p>Cookie: HttpOnly, path {@value #PATH} (it only reaches the auth endpoints), one per store per browser (the API host is
 * shared by every store, so the name carries a short digest of the store slug: signing in to store B never replaces the
 * cookie of store A). Not cleared by logout: it marks the browser, not the session.
 */
@Component
public class StoreDeviceTokens {

    static final String KEY_LABEL = "app-store-device-jwt-v1";
    static final String CREDENTIAL_LABEL = "app-store-device-credential-v1";
    static final String TYPE_DEVICE = "store-device";
    static final String DEVICE_ID_CLAIM = "did";
    static final String CREDENTIAL_CLAIM = "cb";
    static final String TENANT_CLAIM = "tenant";
    public static final String COOKIE_PREFIX = "storeDevice_";
    public static final String PATH = "/api/v1/auth";
    private static final Pattern DEVICE_ID =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    private final SecretKey key;
    private final byte[] credentialKey;
    private final StoreLoginProperties properties;
    private final boolean secure;
    private final String sameSite;

    public StoreDeviceTokens(@Value("${application.security.jwt.secret-key}") String jwtSecret,
                             StoreLoginProperties properties,
                             @Value("${application.security.cookie.secure:true}") boolean secure,
                             @Value("${application.security.cookie.same-site:None}") String sameSite) {
        this.key = Keys.hmacShaKeyFor(derive(jwtSecret, KEY_LABEL));
        this.credentialKey = derive(jwtSecret, CREDENTIAL_LABEL);
        this.properties = properties;
        this.secure = secure;
        this.sameSite = sameSite;
    }

    private static byte[] derive(String jwtSecret, String label) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Decoders.BASE64.decode(jwtSecret), "HmacSHA256"));
            return mac.doFinal(label.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot derive store device key", e);
        }
    }

    /** Keyed digest of a stored password hash (first 16 bytes of HMAC-SHA256, hex). Null hash = empty string. */
    public String credentialBinding(String passwordHash) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(credentialKey, "HmacSHA256"));
            byte[] d = mac.doFinal((passwordHash == null ? "" : passwordHash).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot compute device credential binding", e);
        }
    }

    /** The cookie name of {@code tenantSlug}: a short digest, so no store name appears in the browser's cookie list. */
    public static String cookieName(String tenantSlug) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(("store-device|" + (tenantSlug == null ? "-" : tenantSlug)).getBytes(StandardCharsets.UTF_8));
            return COOKIE_PREFIX + HexFormat.of().formatHex(d, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public String issue(String tenantSlug, String email, String deviceId, String credentialBinding) {
        Date now = new Date();
        return Jwts.builder()
                .subject(email)
                .claim(TENANT_CLAIM, tenantSlug)
                .claim("typ", TYPE_DEVICE)
                .claim(DEVICE_ID_CLAIM, deviceId)
                .claim(CREDENTIAL_CLAIM, credentialBinding)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + properties.getDeviceTtl().toMillis()))
                .signWith(key)
                .compact();
    }

    /**
     * The device id of a well-formed, unexpired device token issued for exactly this tenant and (normalised) email AND bound
     * to {@code credentialBinding}; empty otherwise (absent, forged, expired, another store or email, issued before a
     * password change, any other kind of token).
     */
    public Optional<String> verify(String token, String tenantSlug, String email, String credentialBinding) {
        if (token == null || token.isBlank() || token.length() > 2048 || tenantSlug == null || email == null
                || credentialBinding == null) {
            return Optional.empty();
        }
        try {
            Claims c = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
            Object did = c.get(DEVICE_ID_CLAIM);
            if (!tenantSlug.equals(c.get(TENANT_CLAIM, String.class))
                    || !TYPE_DEVICE.equals(c.get("typ", String.class))
                    || c.get("role") != null
                    || !email.equals(c.getSubject())
                    || c.getExpiration() == null
                    || c.getIssuedAt() == null
                    || !(c.get(CREDENTIAL_CLAIM) instanceof String cb)
                    || !MessageDigest.isEqual(cb.getBytes(StandardCharsets.UTF_8),
                            credentialBinding.getBytes(StandardCharsets.UTF_8))
                    || !(did instanceof String id) || !DEVICE_ID.matcher(id).matches()) {
                return Optional.empty();
            }
            return Optional.of(id);
        } catch (JwtException | IllegalArgumentException | ClassCastException e) {
            return Optional.empty();
        }
    }

    /** The raw device cookie of {@code tenantSlug} on this request, or null. */
    public static String read(HttpServletRequest request, String tenantSlug) {
        Cookie[] cookies = request == null ? null : request.getCookies();
        if (cookies == null) {
            return null;
        }
        String name = cookieName(tenantSlug);
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    /**
     * Sets this store's device cookie after a completed sign-in: the same device id again when {@code previousToken} is a
     * valid cookie of this account under {@code credentialBinding} (renewed lifetime), a new random id otherwise.
     */
    public void remember(HttpServletResponse response, String tenantSlug, String email, String passwordHash,
                         String previousToken) {
        if (response == null || tenantSlug == null || email == null) {
            return;
        }
        String cb = credentialBinding(passwordHash);
        String id = verify(previousToken, tenantSlug, email, cb).orElseGet(() -> UUID.randomUUID().toString());
        response.addHeader("Set-Cookie", ResponseCookie.from(cookieName(tenantSlug), issue(tenantSlug, email, id, cb))
                .httpOnly(true).secure(secure).sameSite(sameSite).path(PATH).maxAge(properties.getDeviceTtl())
                .build().toString());
    }
}
