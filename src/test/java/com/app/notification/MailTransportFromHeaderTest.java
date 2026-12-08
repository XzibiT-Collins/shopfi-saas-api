package com.app.notification;

import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * BRAND-02 (BRAND-01 review L4): a store name in the From display name can hold commas, quotes, {@code <} or line
 * breaks. Both transports must still produce ONE sender, the configured address, with the name intact (control
 * characters flattened to spaces), and a message's own name must win over the configured one.
 */
class MailTransportFromHeaderTest {

    private static final String ADDRESS = "orders@mail.example.com";

    private static MailMessage message(String fromName) {
        return new MailMessage("ignored@example.com", "buyer@example.com", "Hi", "<p>x</p>", List.of(), fromName);
    }

    /** The header as the SMTP transport writes it. */
    private static String smtpFrom(String configuredName, String messageName) throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(mime);
        new SmtpMailTransport(sender, ADDRESS, configuredName).send(message(messageName));
        mime.saveChanges();
        return mime.getHeader("From", null);
    }

    /** The "from" value the Resend transport posts. */
    private static String resendFrom(String configuredName, String messageName) {
        ResendMailTransport t = new ResendMailTransport(new RestTemplate(), "key", "https://api.resend.test", ADDRESS, configuredName);
        return t.formatSender(message(messageName));
    }

    /** Parsed strictly as RFC 822: exactly one address, the configured one, with this display name. */
    private static void assertSingleSender(String header, String expectedName) throws Exception {
        InternetAddress[] parsed = InternetAddress.parseHeader(header, true);
        assertThat(parsed).as(header).hasSize(1);
        assertThat(parsed[0].getAddress()).isEqualTo(ADDRESS);
        assertThat(parsed[0].getPersonal()).isEqualTo(expectedName);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<b>A & B</b> \"Q\"", "Acme, Inc.", "Bob <evil@attacker.test>", "Back\\slash \"store\"",
            "x@y.test, other@z.test", "Plain Store", "Café Étoile"})
    void hostileStoreNames_stayOneSender_inBothTransports(String store) throws Exception {
        assertSingleSender(resendFrom("Platformname", store), store);
        assertSingleSender(smtpFrom("Platformname", store), store);
    }

    @Test
    void resend_alwaysQuotesAndEscapes() {
        assertThat(resendFrom("Platformname", "<b>A & B</b> \"Q\""))
                .isEqualTo("\"<b>A & B</b> \\\"Q\\\"\" <" + ADDRESS + ">");
        assertThat(resendFrom("Acme, Inc.", null)).as("the configured name is quoted too").isEqualTo("\"Acme, Inc.\" <" + ADDRESS + ">");
        assertThat(resendFrom(" ", null)).isEqualTo(ADDRESS);
    }

    @Test
    void lineBreaksCannotInjectAHeader() throws Exception {
        String store = "Acme\r\nBcc: victim@example.com";
        assertSingleSender(resendFrom("Platformname", store), "Acme Bcc: victim@example.com");
        String smtp = smtpFrom("Platformname", store);
        assertThat(smtp).doesNotContain("\r").doesNotContain("\n");
        assertSingleSender(smtp, "Acme Bcc: victim@example.com");
    }

    @Test
    void theMessagesNameWins_elseTheConfiguredName() throws Exception {
        assertSingleSender(resendFrom("Platformname", "Acme Outfitters"), "Acme Outfitters");
        assertSingleSender(smtpFrom("Platformname", "Acme Outfitters"), "Acme Outfitters");
        assertSingleSender(resendFrom("Platformname", null), "Platformname");
        assertSingleSender(smtpFrom("Platformname", null), "Platformname");
    }
}
