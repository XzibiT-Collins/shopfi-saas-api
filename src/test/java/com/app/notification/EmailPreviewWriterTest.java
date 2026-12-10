package com.app.notification;

import com.app.tenancy.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * EMAIL-01: writes every sample e-mail (HTML and its text part) to {@code target/email-previews/} so they can be looked at
 * in a browser and screenshotted at 640px and 360px. Sample data only (EmailSamples); nothing is sent.
 */
class EmailPreviewWriterTest {

    static final Path OUT = Path.of("target", "email-previews");

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void writesAPreviewOfEveryEmail() throws IOException {
        Files.createDirectories(OUT);
        List<MailMessage> sent = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (EmailSamples.Sample s : EmailSamples.serviceSamples()) {
            s.send().accept(EmailSamples.service(sent));
            TenantContext.clear();
            names.add(s.name());
        }
        for (EmailSamples.BillingSample b : EmailSamples.billingSamples()) {
            EmailSamples.billing(sent).send(b.kind(), "owner@shop.test", b.vars());
            names.add("billing-" + b.name().toLowerCase().replace('_', '-'));
        }
        assertThat(sent).hasSameSizeAs(names);
        StringBuilder index = new StringBuilder("<!DOCTYPE html><html lang=\"en\"><meta charset=\"UTF-8\"><title>E-mail previews</title><body><ul>");
        for (int i = 0; i < sent.size(); i++) {
            MailMessage m = sent.get(i);
            Files.writeString(OUT.resolve(names.get(i) + ".html"), m.html(), StandardCharsets.UTF_8);
            Files.writeString(OUT.resolve(names.get(i) + ".txt"), "Subject: " + m.subject() + "\n\n" + m.text(), StandardCharsets.UTF_8);
            index.append("<li><a href=\"").append(names.get(i)).append(".html\">").append(names.get(i)).append("</a>: ")
                    .append(m.subject().replace("&", "&amp;").replace("<", "&lt;")).append("</li>");
        }
        Files.writeString(OUT.resolve("index.html"), index.append("</ul></body></html>").toString(), StandardCharsets.UTF_8);
    }
}
