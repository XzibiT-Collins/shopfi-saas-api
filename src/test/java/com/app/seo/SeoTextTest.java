package com.app.seo;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** SEO-01: owner-typed SEO text is stored as one line of plain text (control characters stripped, blank = none). */
class SeoTextTest {

    @Test
    void nullAndBlankBecomeNull() {
        assertThat(SeoText.clean(null)).isNull();
        assertThat(SeoText.clean("")).isNull();
        assertThat(SeoText.clean("   \t\n ")).isNull();
        assertThat(SeoText.clean("\u0000\u0007\u001b")).isNull();
    }

    @Test
    void controlCharactersAreStrippedAndWhitespaceCollapsed() {
        assertThat(SeoText.clean("  Fresh\u0000 bread\u0007\r\n daily\t ")).isEqualTo("Fresh bread daily");
        assertThat(SeoText.clean("a\u0085b\u009fc")).isEqualTo("abc"); // C1 controls
        assertThat(SeoText.clean("line sep para")).isEqualTo("line sep para"); // JS line terminators
        assertThat(SeoText.clean("zero​width﻿")).isEqualTo("zerowidth"); // invisible format characters
        assertThat(SeoText.clean("bidi‮evil⁦x")).isEqualTo("bidievilx");
    }

    @Test
    void markupIsKeptAsPlainTextNotInterpreted() {
        // stored as typed: escaping is the renderer's job (React text, JSON-LD serialiser)
        assertThat(SeoText.clean("<b>Tom & Jerry</b> \"quoted\"")).isEqualTo("<b>Tom & Jerry</b> \"quoted\"");
    }

    @Test
    void unicodeLettersAndEmojiSurvive() {
        assertThat(SeoText.clean("Café Akwaaba 🍞")).isEqualTo("Café Akwaaba 🍞");
    }

    @Test
    void limitsArePinned() {
        assertThat(SeoText.TITLE_MAX).isEqualTo(70);
        assertThat(SeoText.TITLE_RECOMMENDED).isEqualTo(60);
        assertThat(SeoText.DESCRIPTION_MAX).isEqualTo(160);
        assertThat(SeoText.ALT_MAX).isEqualTo(150);
    }
}
