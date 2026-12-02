package com.example.perfume_budget.platform.billing.lock;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Registers the PLAN-07a store lock for every MVC handler (the exemptions live in {@link StoreLockPaths}). */
@Configuration
public class StoreLockWebConfig implements WebMvcConfigurer {

    private final StoreLockInterceptor interceptor;

    public StoreLockWebConfig(StoreLockInterceptor interceptor) {
        this.interceptor = interceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(interceptor).addPathPatterns("/**");
    }
}
