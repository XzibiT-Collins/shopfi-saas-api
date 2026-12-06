package com.app.config;

import com.app.notification.MailTransport;
import com.app.notification.ResendMailTransport;
import com.app.notification.SmtpMailTransport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.web.client.RestTemplate;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class MailTransportConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(MailTransportConfiguration.class)
            .withBean(JavaMailSender.class, () -> org.mockito.Mockito.mock(JavaMailSender.class))
            .withBean(RestTemplate.class, RestTemplate::new);

    @Test
    void loadsSmtpTransportByDefault() {
        contextRunner
                .withPropertyValues(
                        "notification.email.from-address=sender@example.com",
                        "notification.email.from-name=Widget Budget"
                )
                .run(context -> {
                    MailTransport transport = context.getBean(MailTransport.class);
                    assertInstanceOf(SmtpMailTransport.class, transport);
                });
    }

    @Test
    void loadsResendTransportWhenConfigured() {
        contextRunner
                .withPropertyValues(
                        "notification.email.provider=resend",
                        "notification.email.from-address=sender@example.com",
                        "notification.email.from-name=Widget Budget",
                        "notification.email.resend.api-key=resend-api-key"
                )
                .run(context -> {
                    MailTransport transport = context.getBean(MailTransport.class);
                    assertInstanceOf(ResendMailTransport.class, transport);
                });
    }

    /** BRAND-01: with no NOTIFICATION_EMAIL_FROM_NAME the sender display name is the product name (APP_NAME). */
    @Test
    void senderNameDefaultsToTheProductName() throws Exception {
        String line = Files.readAllLines(Path.of("src/main/resources/application.properties")).stream()
                .filter(l -> l.startsWith("notification.email.from-name=")).findFirst().orElseThrow();
        contextRunner
                .withPropertyValues(line, "app.brand.name=Brandtest", "notification.email.from-address=sender@example.com")
                .run(context -> assertThat(org.springframework.test.util.ReflectionTestUtils.getField(
                        context.getBean(MailTransport.class), "fromName")).isEqualTo("Brandtest"));
        contextRunner
                .withPropertyValues(line, "app.brand.name=Brandtest", "NOTIFICATION_EMAIL_FROM_NAME=Support Desk",
                        "notification.email.from-address=sender@example.com")
                .run(context -> assertThat(org.springframework.test.util.ReflectionTestUtils.getField(
                        context.getBean(MailTransport.class), "fromName")).isEqualTo("Support Desk"));
        contextRunner
                .withPropertyValues("notification.email.provider=resend", "app.brand.name=Northwind",
                        "notification.email.from-address=sender@example.com", "notification.email.resend.api-key=k")
                .run(context -> assertThat(org.springframework.test.util.ReflectionTestUtils.getField(
                        context.getBean(MailTransport.class), "fromName")).isEqualTo("Northwind"));
    }
}
