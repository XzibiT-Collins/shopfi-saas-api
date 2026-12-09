package com.app.notification;

import jakarta.mail.BodyPart;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** EMAIL-01: the plain-text alternative goes out from BOTH transports (multipart/alternative over SMTP, {@code text} on Resend). */
class MailTextPartTransportTest {

    private static final String HTML = "<p>Your code: <strong>482916</strong></p>";
    private static final String TEXT = "Your verification code is 482916";

    private static MimeMessage smtpSend(MailMessage message) throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage mime = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(mime);
        new SmtpMailTransport(sender, "sender@example.com", "Widget Budget").send(message);
        mime.saveChanges();
        // round-trip through the wire format, as a receiving client sees it
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        mime.writeTo(out);
        return new MimeMessage(Session.getInstance(new Properties()), new java.io.ByteArrayInputStream(out.toByteArray()));
    }

    /** Every leaf part as "content-type :: content". */
    private static List<String> leaves(Part part) throws Exception {
        List<String> out = new ArrayList<>();
        Object content = part.getContent();
        if (content instanceof Multipart mp) {
            for (int i = 0; i < mp.getCount(); i++) {
                BodyPart b = mp.getBodyPart(i);
                out.addAll(leaves(b));
            }
        } else if (content instanceof String s) {
            out.add(part.getContentType().toLowerCase() + " :: " + s);
        } else {
            out.add(part.getContentType().toLowerCase() + " :: <binary>");
        }
        return out;
    }

    @Test
    void smtp_sendsTextAndHtmlAsMultipartAlternative() throws Exception {
        MimeMessage mime = smtpSend(new MailMessage("x@example.com", "user@example.com", "482916 is your code", HTML,
                List.of(), null, TEXT));
        String raw = new String(toBytes(mime), StandardCharsets.UTF_8).toLowerCase();
        assertThat(raw).contains("multipart/alternative");
        List<String> leaves = leaves(mime);
        assertThat(leaves).hasSize(2);
        assertThat(leaves.get(0)).startsWith("text/plain").contains(TEXT);
        assertThat(leaves.get(1)).startsWith("text/html").contains("<strong>482916</strong>");
    }

    @Test
    void smtp_textAndAnAttachment_keepBothBodiesAndTheFile() throws Exception {
        MimeMessage mime = smtpSend(new MailMessage("x@example.com", "user@example.com", "Invoice", HTML,
                List.of(new MailAttachment("invoice.pdf", "application/pdf", new byte[]{'%', 'P', 'D', 'F'})), null, TEXT));
        List<String> leaves = leaves(mime);
        assertThat(leaves).anySatisfy(l -> assertThat(l).startsWith("text/plain").contains(TEXT));
        assertThat(leaves).anySatisfy(l -> assertThat(l).startsWith("text/html").contains("482916"));
        assertThat(leaves).anySatisfy(l -> assertThat(l).startsWith("application/pdf"));
    }

    @Test
    void smtp_withoutText_staysAPlainHtmlMessage() throws Exception {
        MimeMessage mime = smtpSend(new MailMessage("x@example.com", "user@example.com", "Hi", HTML));
        assertThat(leaves(mime)).singleElement().satisfies(l -> assertThat(l).startsWith("text/html"));
    }

    @Test
    void resend_postsTheTextField() {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rest);
        server.expect(ExpectedCount.once(), requestTo("https://api.resend.com/emails"))
                .andExpect(method(POST))
                .andExpect(jsonPath("$.html").value(HTML))
                .andExpect(jsonPath("$.text").value(TEXT))
                .andRespond(withSuccess("{\"id\":\"email_1\"}", MediaType.APPLICATION_JSON));
        new ResendMailTransport(rest, "key", "https://api.resend.com", "sender@example.com", "Widget Budget")
                .send(new MailMessage("x@example.com", "user@example.com", "482916 is your code", HTML, List.of(), null, TEXT));
        server.verify();
    }

    @Test
    void resend_withoutText_omitsTheField() {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rest);
        server.expect(ExpectedCount.once(), requestTo("https://api.resend.com/emails"))
                .andExpect(jsonPath("$.text").doesNotExist())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andRespond(withSuccess("{\"id\":\"email_1\"}", MediaType.APPLICATION_JSON));
        new ResendMailTransport(rest, "key", "https://api.resend.com", "sender@example.com", "Widget Budget")
                .send(new MailMessage("x@example.com", "user@example.com", "Hi", HTML));
        server.verify();
    }

    private static byte[] toBytes(MimeMessage m) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        m.writeTo(out);
        return out.toByteArray();
    }
}
