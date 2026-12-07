package com.app.config.brand;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** BRAND-01: APP_NAME is the single, required source of the product name. */
class BrandPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(BrandConfig.class);

    @Test
    void appNameIsBoundFromTheEnvNameThroughApplicationProperties() {
        runner.withPropertyValues("app.brand.name=${APP_NAME:}", "APP_NAME=Northwind Market").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(BrandProperties.class).name()).isEqualTo("Northwind Market");
        });
    }

    @Test
    void surroundingWhitespaceIsDropped() {
        runner.withPropertyValues("app.brand.name=  Brandtest \t").run(ctx ->
                assertThat(ctx.getBean(BrandProperties.class).name()).isEqualTo("Brandtest"));
    }

    @Test
    void aMissingAppNameStopsStartupWithAClearMessage() {
        runner.run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(rootMessage(ctx.getStartupFailure())).isEqualTo(BrandProperties.MISSING).contains("APP_NAME");
        });
    }

    @Test
    void aBlankAppNameStopsStartupWithAClearMessage() {
        for (String blank : new String[]{"", "   ", "\t"}) {
            runner.withPropertyValues("app.brand.name=${APP_NAME:}", "APP_NAME=" + blank).run(ctx -> {
                assertThat(ctx).as("blank '%s'", blank).hasFailed();
                assertThat(rootMessage(ctx.getStartupFailure())).isEqualTo(BrandProperties.MISSING);
            });
        }
        runner.withPropertyValues("app.brand.name=${APP_NAME:}").run(ctx -> assertThat(ctx).as("APP_NAME unset").hasFailed());
    }

    /** The shipped property file reads APP_NAME with an EMPTY default: no product name is baked into the build. */
    @Test
    void theShippedPropertiesHaveNoDefaultName() throws Exception {
        String props = Files.readString(Path.of("src/main/resources/application.properties"));
        assertThat(props).contains("\napp.brand.name=${APP_NAME:}\n");
        for (String profile : new String[]{"dev", "prod"}) {
            assertThat(Files.readString(Path.of("src/main/resources/application-" + profile + ".properties")))
                    .as(profile).doesNotContain("app.brand.name=").doesNotContain("APP_NAME:");
        }
    }

    private static String rootMessage(Throwable t) {
        Throwable r = t;
        while (r.getCause() != null) {
            r = r.getCause();
        }
        return r.getMessage();
    }
}
