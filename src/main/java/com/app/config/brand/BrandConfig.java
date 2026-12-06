package com.app.config.brand;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** BRAND-01: binds and validates {@link BrandProperties} (startup fails when APP_NAME is missing or blank). */
@Configuration
@EnableConfigurationProperties(BrandProperties.class)
public class BrandConfig {
}
