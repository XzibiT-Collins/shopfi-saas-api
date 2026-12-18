package com.app.platform.auth;

import com.app.platform.enums.PlatformRole;
import com.app.tenancy.TenantContext;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Date;
import java.util.Optional;

/**
 * Issues and verifies platform super-admin JWTs.
 *
 * <p>Separation from tenant tokens is enforced twice: (1) the signing key is DERIVED from the tenant key with
 * HMAC-SHA256 over a fixed label, so a token minted for a tenant never verifies here and a platform token never
 * verifies in the tenant {@code JWTUtil}; (2) every token must carry {@code tenant="__platform__"},
 * {@code role=SUPER_ADMIN} and a {@code typ} of {@code access} or {@code refresh}, checked on every parse.
 * Tokens are never logged.
 */
@Component
public class PlatformJwtService {

    public static final String TYPE_ACCESS = "access";
    public static final String TYPE_REFRESH = "refresh";
    static final String KEY_LABEL = "app-platform-jwt-v1";

    private final SecretKey key;
    private final PlatformAuthProperties properties;

    public PlatformJwtService(@Value("${application.security.jwt.secret-key}") String jwtSecret,
                              PlatformAuthProperties properties) {
        this.key = deriveKey(jwtSecret);
        this.properties = properties;
    }

    static SecretKey deriveKey(String jwtSecret) {
        try {
            byte[] base = Decoders.BASE64.decode(jwtSecret);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(base, "HmacSHA256"));
            return Keys.hmacShaKeyFor(mac.doFinal(KEY_LABEL.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot derive platform JWT key", e);
        }
    }

    public String issueAccess(Long adminId, String email, String fullName) {
        return issueAccess(adminId, email, fullName, 0);
    }

    public String issueRefresh(Long adminId, String email, String fullName) {
        return issueRefresh(adminId, email, fullName, 0);
    }

    /** API-RD-07: {@code tokenVersion} is the admin's {@code token_version}, minted into the {@code tv} claim. */
    public String issueAccess(Long adminId, String email, String fullName, int tokenVersion) {
        return issue(adminId, email, fullName, TYPE_ACCESS, properties.getAccessTtl(), tokenVersion);
    }

    public String issueRefresh(Long adminId, String email, String fullName, int tokenVersion) {
        return issue(adminId, email, fullName, TYPE_REFRESH, properties.getRefreshTtl(), tokenVersion);
    }

    /** The token's {@code tv} claim; 0 when absent (a token minted before the claim existed is version 0). */
    public static int tokenVersion(Claims claims) {
        return claims.get(TOKEN_VERSION_CLAIM) instanceof Number n ? n.intValue() : 0;
    }

    static final String TOKEN_VERSION_CLAIM = "tv";

    private String issue(Long adminId, String email, String fullName, String type, Duration ttl, int tokenVersion) {
        Date now = new Date();
        return Jwts.builder()
                .claim(TOKEN_VERSION_CLAIM, tokenVersion)
                .subject(email)
                .claim("tenant", TenantContext.PLATFORM_SLUG)
                .claim("role", PlatformRole.SUPER_ADMIN.name())
                .claim("typ", type)
                .claim("userId", adminId)
                .claim("fullName", fullName)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + ttl.toMillis()))
                .signWith(key)
                .compact();
    }

    /** LAUNCH-01: marks a browser that signed in to {@code email} before. Never an auth credential (no role claim). */
    public static final String TYPE_DEVICE = "device";
    static final String DEVICE_ID_CLAIM = "did";
    private static final java.util.regex.Pattern DEVICE_ID =
            java.util.regex.Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    /** A device token for the (normalised) {@code email} and {@code deviceId}, valid for {@code platform.auth.device-ttl}. */
    public String issueDevice(String email, String deviceId) {
        Date now = new Date();
        return Jwts.builder()
                .subject(email)
                .claim("tenant", TenantContext.PLATFORM_SLUG)
                .claim("typ", TYPE_DEVICE)
                .claim(DEVICE_ID_CLAIM, deviceId)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + properties.getDeviceTtl().toMillis()))
                .signWith(key)
                .compact();
    }

    /**
     * The device id of a well-formed, unexpired device token issued for exactly {@code email} (already normalised); empty
     * otherwise (absent, forged, expired, another email, an access or refresh token).
     */
    public Optional<String> verifyDevice(String token, String email) {
        if (token == null || token.isBlank() || email == null) {
            return Optional.empty();
        }
        try {
            Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
            Object did = claims.get(DEVICE_ID_CLAIM);
            if (!TenantContext.PLATFORM_SLUG.equals(claims.get("tenant", String.class))
                    || !TYPE_DEVICE.equals(claims.get("typ", String.class))
                    || claims.get("role") != null
                    || !email.equals(claims.getSubject())
                    || claims.getExpiration() == null
                    || claims.getIssuedAt() == null
                    || !(did instanceof String id) || !DEVICE_ID.matcher(id).matches()) {
                return Optional.empty();
            }
            return Optional.of(id);
        } catch (JwtException | IllegalArgumentException | ClassCastException e) {
            return Optional.empty();
        }
    }

    /** The verified claims when the token is a well-formed, unexpired platform SUPER_ADMIN token of {@code type}. */
    public Optional<Claims> verify(String token, String type) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        try {
            Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
            if (!TenantContext.PLATFORM_SLUG.equals(claims.get("tenant", String.class))
                    || !PlatformRole.SUPER_ADMIN.name().equals(claims.get("role", String.class))
                    || !type.equals(claims.get("typ", String.class))
                    || claims.getSubject() == null
                    || claims.getExpiration() == null
                    || claims.getIssuedAt() == null) {
                return Optional.empty();
            }
            return Optional.of(claims);
        } catch (JwtException | IllegalArgumentException | ClassCastException e) {
            return Optional.empty();
        }
    }
}
