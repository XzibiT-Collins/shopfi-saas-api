package com.app.catalog.media;

import com.app.checkout.AbstractCheckoutIntegrationTest;
import com.app.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * MEDIA-01 base: the real app on PostgreSQL (tenants acme and bravo), with the catalog image storage replaced by a
 * recording fake (no network): every stored file gets URL {@code https://img.test/m<n>.<ext>} and key
 * {@code images/m<n>}; {@link #deleted} lists the keys deleted from storage. One shared Spring context for all MEDIA-01
 * integration classes.
 */
public abstract class AbstractMediaIntegrationTest extends AbstractCheckoutIntegrationTest {

    @MockitoBean
    protected CatalogImageStorage storage;

    protected final List<String> stored = new CopyOnWriteArrayList<>();
    protected final List<String> deleted = new CopyOnWriteArrayList<>();
    private final AtomicInteger seq = new AtomicInteger();

    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};
    static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16};

    /** Front-desk permission rows reference users (FK); remove them before the base class deletes the users. */
    @org.junit.jupiter.api.AfterEach
    void dropPermissionOverrides() {
        jdbc.update("DELETE FROM tenant_acme.front_desk_user_permission_overrides");
        jdbc.update("DELETE FROM tenant_bravo.front_desk_user_permission_overrides");
    }

    @BeforeEach
    void fakeStorage() {
        reset(storage);
        stored.clear();
        deleted.clear();
        when(storage.store(any())).thenAnswer(inv -> {
            int n = seq.incrementAndGet();
            String key = "images/m" + n;
            stored.add(key);
            return new StoredImage("https://img.test/m" + n + ".png", key);
        });
        doAnswer(inv -> {
            deleted.add(inv.getArgument(0));
            return null;
        }).when(storage).delete(anyString());
    }

    protected static MockMultipartFile png(String part) {
        return new MockMultipartFile(part, "photo.png", "image/png", PNG);
    }

    protected static MockMultipartFile jpeg(String part) {
        return new MockMultipartFile(part, "photo.jpg", "image/jpeg", JPEG);
    }

    protected Cookie admin(TestTenant t) {
        Map<String, Object> a = jdbc.queryForMap("SELECT id, email, full_name FROM " + t.schemaName() + ".users WHERE email = ?",
                t.adminEmail());
        return new Cookie("accessToken", tenants.runAs(t, () -> jwtUtil.generateAccessToken((String) a.get("email"), "ADMIN",
                ((Number) a.get("id")).longValue(), (String) a.get("full_name"))));
    }

    /** A front-desk account of {@code t} holding exactly {@code permissions}. */
    protected Cookie frontDesk(TestTenant t, String email, String... permissions) {
        Long id = jdbc.queryForObject("INSERT INTO " + t.schemaName() + ".users (full_name, email, password, roles, is_active, email_verified, created_at) "
                + "VALUES ('Desk', ?, 'x', 'FRONT_DESK', true, true, now()) RETURNING id", Long.class, email);
        for (String p : permissions) {
            jdbc.update("INSERT INTO " + t.schemaName() + ".front_desk_user_permission_overrides (user_id, permission, allowed, created_at) "
                    + "VALUES (?, ?, true, now())", id, p);
        }
        return new Cookie("accessToken", tenants.runAs(t, () -> jwtUtil.generateAccessToken(email, "FRONT_DESK", id, "Desk")));
    }

    protected MvcResult run(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn();
    }

    protected MvcResult run(MockHttpServletRequestBuilder b, TestTenant t, Cookie who) throws Exception {
        b.header("X-Tenant-ID", t.slug());
        if (who != null) {
            b.cookie(who);
        }
        return mvc.perform(b).andReturn();
    }

    protected JsonNode ok(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    protected void assertError(MvcResult r, int status, String code) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(status);
        if (code != null) {
            assertThat(body(r).at("/data/code").asText()).as(r.getResponse().getContentAsString()).isEqualTo(code);
        }
    }

    protected int status(MvcResult r) {
        return r.getResponse().getStatus();
    }

    /** Prints the response as a contract example (grep "MEDIA01-EXAMPLE" in the test log). */
    protected void example(String name, MvcResult r) throws Exception {
        System.out.println("MEDIA01-EXAMPLE " + name + " " + r.getResponse().getStatus() + " " + r.getResponse().getContentAsString());
    }
}
