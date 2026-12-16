package com.app.catalog.media;

import com.app.support.PostgresAvailableCondition;
import com.app.support.PostgresTestDatabase;
import com.app.support.TestDatabaseGuard;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MEDIA-01: the REAL tenant migrations V54 (category names + image columns) and V55 (product_images) on scratch schemas.
 * An existing tenant is migrated to V53, given the category names the old code wrote (UPPER CASE, duplicates a rename
 * could create, stray whitespace), then V54 runs: ALL-CAPS names become readable, mixed case stays, case-insensitive
 * duplicates are made distinct (oldest keeps its name), slugs never change, the case-insensitive unique index exists, a
 * re-run changes nothing. V55: the gallery table with its cascade, position check and deferred unique position.
 */
@ExtendWith(PostgresAvailableCondition.class)
class MediaMigrationsTest {

    private final List<String> scratch = new ArrayList<>();

    private String newSchema() {
        String s = "media01_mig_" + System.nanoTime();
        scratch.add(s);
        return s;
    }

    private static Flyway flyway(String schema, String target) {
        TestDatabaseGuard.requireDisposable(PostgresTestDatabase.URL);
        FluentConfiguration cfg = Flyway.configure().dataSource(PostgresTestDatabase.URL, PostgresTestDatabase.USER, PostgresTestDatabase.PASSWORD)
                .schemas(schema).defaultSchema(schema).locations("classpath:db/migrations/tenant");
        return (target == null ? cfg : cfg.target(target)).load();
    }

    @AfterEach
    void dropScratch() throws SQLException {
        try (Connection c = PostgresTestDatabase.connect(); Statement st = c.createStatement()) {
            for (String s : scratch) {
                st.execute("DROP SCHEMA IF EXISTS " + s + " CASCADE");
            }
        }
    }

    private static void sql(String schema, String sql) throws SQLException {
        try (Connection c = PostgresTestDatabase.connect(); Statement st = c.createStatement()) {
            st.execute("SET search_path TO " + schema);
            st.execute(sql);
        }
    }

    private static List<String> rows(String schema, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = PostgresTestDatabase.connect(); Statement st = c.createStatement()) {
            st.execute("SET search_path TO " + schema);
            try (ResultSet rs = st.executeQuery(sql)) {
                int n = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    StringBuilder b = new StringBuilder();
                    for (int i = 1; i <= n; i++) {
                        b.append(i > 1 ? "|" : "").append(rs.getString(i));
                    }
                    out.add(b.toString());
                }
            }
        }
        return out;
    }

    private static void category(String schema, long id, String name, String slug) throws SQLException {
        sql(schema, "INSERT INTO categories (id, name, slug, description, created_at) VALUES (" + id + ", '"
                + name.replace("'", "''") + "', '" + slug + "', 'd', now())");
    }

    @Test
    void v54_makesAllCapsNamesReadable_keepsMixedCase_resolvesCaseDuplicates_andKeepsSlugs() throws Exception {
        String s = newSchema();
        flyway(s, "53").migrate();
        category(s, 1, "MEN'S SHOES", "men-s-shoes");
        category(s, 2, "  KIDS   &  BABY ", "kids-baby");
        category(s, 3, "Kids & Baby", "kids-baby-2");      // a rename used to skip the duplicate check
        category(s, 4, "iPhone cases", "iphone-cases");
        category(s, 5, "2024", "2024");                     // no letters: unchanged
        category(s, 6, "DON'T MISS", "don-t-miss");
        category(s, 7, "T-SHIRTS", "t-shirts");
        category(s, 8, "t-shirts", "t-shirts-2");
        category(s, 9, "KIDS & BABY", "kids-baby-3");       // a third member of the same group

        flyway(s, "54").migrate();

        assertThat(rows(s, "SELECT id, name, slug FROM categories ORDER BY id")).containsExactly(
                "1|Men's Shoes|men-s-shoes",
                "2|Kids & Baby|kids-baby",
                "3|Kids & Baby (3)|kids-baby-2",
                "4|iPhone cases|iphone-cases",
                "5|2024|2024",
                "6|Don't Miss|don-t-miss",
                "7|T-Shirts|t-shirts",
                "8|t-shirts (8)|t-shirts-2",
                "9|Kids & Baby (9)|kids-baby-3");

        // the case-insensitive unique index now holds
        assertThatThrownBy(() -> category(s, 10, "MEN'S shoes", "x-10")).isInstanceOf(SQLException.class)
                .hasMessageContaining("uq_categories_name_lower");
        assertThat(rows(s, "SELECT column_name FROM information_schema.columns WHERE table_schema = '" + s
                + "' AND table_name = 'categories' AND column_name LIKE 'image%' ORDER BY column_name"))
                .containsExactly("image_alt", "image_public_id", "image_url");

        // re-runnable: replay tests delete the history row and run it again; nothing changes
        sql(s, "DELETE FROM flyway_schema_history WHERE version = '54'");
        flyway(s, "54").migrate();
        assertThat(rows(s, "SELECT name FROM categories ORDER BY id")).containsExactly("Men's Shoes", "Kids & Baby",
                "Kids & Baby (3)", "iPhone cases", "2024", "Don't Miss", "T-Shirts", "t-shirts (8)", "Kids & Baby (9)");
    }

    @Test
    void v55_galleryTable_cascadesWithItsProduct_checksPosition_andDefersTheUniquePosition() throws Exception {
        String s = newSchema();
        flyway(s, null).migrate();
        String p = rows(s, "INSERT INTO products (name, slug, sku, stock_quantity, created_at) VALUES ('P', 'p-m', 'P-M', 0, now()) RETURNING id").get(0);
        sql(s, "INSERT INTO product_images (product_id, url, position) VALUES (" + p + ", 'u1', 1), (" + p + ", 'u2', 2)");

        assertThatThrownBy(() -> sql(s, "INSERT INTO product_images (product_id, url, position) VALUES (" + p + ", 'u5', 5)"))
                .hasMessageContaining("ck_product_images_position");
        assertThatThrownBy(() -> sql(s, "INSERT INTO product_images (product_id, url, position) VALUES (" + p + ", 'u3', 2)"))
                .hasMessageContaining("uq_product_images_product_position");
        // a swap inside one transaction is fine (checked at commit)
        sql(s, "BEGIN; UPDATE product_images SET position = 2 WHERE url = 'u1'; UPDATE product_images SET position = 1 WHERE url = 'u2'; COMMIT;");
        assertThat(rows(s, "SELECT url FROM product_images ORDER BY position")).containsExactly("u2", "u1");

        sql(s, "DELETE FROM products WHERE id = " + p);
        assertThat(rows(s, "SELECT count(*) FROM product_images")).containsExactly("0");
    }
}
