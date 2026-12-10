package com.app.notification;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** EMAIL-01: the plain-text alternative derived from a rendered e-mail. */
class PlainTextTest {

    @Test
    void headStyleAndCommentsAreDropped_blocksBecomeLines_entitiesAreDecoded() {
        String html = "<!DOCTYPE html><html><head><title>T</title><style>.a{color:red}</style></head><body>"
                + "<!-- hidden --><h1>Hello &amp; welcome</h1><p>Line&nbsp;one<br>Line two</p>"
                + "<table><tr><td>Subtotal</td><td>GHS 10.00</td></tr></table>&copy; 2026 A&#39;s &#x41;</body></html>";
        String text = PlainText.fromHtml(html);
        assertThat(text).doesNotContain("color:red").doesNotContain("hidden").doesNotContain("<").doesNotContain("T\n");
        assertThat(text).contains("Hello & welcome\n").contains("Line one\nLine two").contains("Subtotal  GHS 10.00")
                .contains("© 2026 A's A");
    }

    @Test
    void dataTextReplacesAnElementsContent_andAnEmptyOneSkipsIt() {
        String html = "<div data-text=\"\">preheader</div><table data-text=\"Your verification code is 482916\"><tr><td>"
                + "<div>Your code</div><div>482916</div></td></tr></table><div data-text=\"\"><div>nested</div><div>x</div></div><p>after</p>";
        String text = PlainText.fromHtml(html);
        assertThat(text).isEqualTo("Your verification code is 482916\n\nafter");
    }

    @Test
    void linksKeepTheirAddress_unlessTheLabelIsTheAddress() {
        String text = PlainText.fromHtml("<p><a href=\"https://x.test/reset?t=1&amp;u=2\">Reset password</a></p>"
                + "<p><a href=\"https://x.test/a\">https://x.test/a</a></p><p><a href=\"#\">nowhere</a></p>");
        assertThat(text).contains("Reset password: https://x.test/reset?t=1&u=2").contains("https://x.test/a\n")
                .doesNotContain("https://x.test/a: ").contains("nowhere").doesNotContain("#");
    }

    @Test
    void whitespaceIsCollapsed_andBlankLinesAreAtMostOne() {
        String text = PlainText.fromHtml("<div>  a \n   b  </div><div></div><div></div><div>c</div>");
        assertThat(text).isEqualTo("a b\n\nc");
    }
}
