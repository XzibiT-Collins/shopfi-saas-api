package com.app.security;

import com.app.filter.JWTUtil;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.http.Cookie;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** LOGIN-RL-01: the store device cookie is bound to tenant, email and the current password hash, and is nothing else. */
class StoreDeviceTokensTest {

    private static final String SECRET = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());
    private final StoreDeviceTokens tokens = new StoreDeviceTokens(SECRET, new StoreLoginProperties(), true, "None");
    private static final String ID = "0f0e0d0c-0b0a-0908-0706-050403020100";

    @Test
    void verifiesOnlyForTheSameTenantEmailAndPasswordHash() {
        String cb = tokens.credentialBinding("$2a$12$hashA");
        String t = tokens.issue("acme", "a@x.io", ID, cb);
        assertThat(tokens.verify(t, "acme", "a@x.io", cb)).contains(ID);
        assertThat(tokens.verify(t, "bravo", "a@x.io", cb)).isEmpty();
        assertThat(tokens.verify(t, "acme", "b@x.io", cb)).isEmpty();
        assertThat(tokens.verify(t, "acme", "a@x.io", tokens.credentialBinding("$2a$12$hashB")))
                .as("a password change voids the cookie").isEmpty();
        assertThat(tokens.verify(t + "x", "acme", "a@x.io", cb)).isEmpty();
        assertThat(tokens.verify(null, "acme", "a@x.io", cb)).isEmpty();
    }

    @Test
    void anotherKeyOrATenantJwtNeverVerifies() {
        StoreDeviceTokens other = new StoreDeviceTokens(
                Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes()), new StoreLoginProperties(), true, "None");
        String cb = tokens.credentialBinding("h");
        assertThat(tokens.verify(other.issue("acme", "a@x.io", ID, other.credentialBinding("h")), "acme", "a@x.io", cb)).isEmpty();
        assertThat(other.credentialBinding("h")).isNotEqualTo(cb);
        // the bindings never expose the hash
        assertThat(cb).hasSize(32).doesNotContain("h");
    }

    @Test
    void cookiePerStore_rememberKeepsAValidId_andIssuesANewOneOtherwise() {
        assertThat(StoreDeviceTokens.cookieName("acme")).startsWith("storeDevice_").isNotEqualTo(StoreDeviceTokens.cookieName("bravo"))
                .doesNotContain("acme");
        MockHttpServletResponse r = new MockHttpServletResponse();
        tokens.remember(r, "acme", "a@x.io", "hash", tokens.issue("acme", "a@x.io", ID, tokens.credentialBinding("hash")));
        Cookie c = r.getCookie(StoreDeviceTokens.cookieName("acme"));
        assertThat(c).isNotNull();
        assertThat(c.isHttpOnly()).isTrue();
        assertThat(c.getSecure()).isTrue();
        assertThat(c.getPath()).isEqualTo("/api/v1/auth");
        assertThat(c.getMaxAge()).isEqualTo(90 * 24 * 3600);
        assertThat(tokens.verify(c.getValue(), "acme", "a@x.io", tokens.credentialBinding("hash"))).contains(ID);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setCookies(new Cookie(StoreDeviceTokens.cookieName("acme"), "v"), new Cookie(StoreDeviceTokens.cookieName("bravo"), "w"));
        assertThat(StoreDeviceTokens.read(req, "acme")).isEqualTo("v");
        assertThat(StoreDeviceTokens.read(req, "bravo")).isEqualTo("w");

        MockHttpServletResponse fresh = new MockHttpServletResponse();
        tokens.remember(fresh, "acme", "a@x.io", "newHash", c.getValue()); // old hash: a new id
        String v = fresh.getCookie(StoreDeviceTokens.cookieName("acme")).getValue();
        assertThat(tokens.verify(v, "acme", "a@x.io", tokens.credentialBinding("newHash"))).isPresent().get().isNotEqualTo(ID);
    }

    @Test
    void aDeviceTokenIsNotATenantSessionToken() {
        JWTUtil jwt = new JWTUtil();
        org.springframework.test.util.ReflectionTestUtils.setField(jwt, "jwtSecret", SECRET);
        String t = tokens.issue("acme", "a@x.io", ID, tokens.credentialBinding("h"));
        assertThat(jwtVerifies(jwt, t)).isFalse();
    }

    private static boolean jwtVerifies(JWTUtil jwt, String token) {
        try {
            jwt.extractAllClaims(token);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
