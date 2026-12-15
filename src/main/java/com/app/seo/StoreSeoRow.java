package com.app.seo;

/** SEO-01: native projection of the two SEO columns of the singleton {@code store_settings} row. */
public interface StoreSeoRow {
    String getSeoTitle();

    String getSeoDescription();
}
