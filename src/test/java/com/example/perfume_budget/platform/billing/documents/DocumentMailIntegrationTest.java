package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.notification.MailMessage;
import com.example.perfume_budget.notification.MailTransport;
import com.example.perfume_budget.platform.billing.outbox.BillingMailService;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxDrainer;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.thymeleaf.TemplateEngine;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-05 AC6 (billing.md 10.5, 16): the "document available" e-mail goes through the master outbox, once per document, with an ESCAPED
 * template and a subject without control characters; the PDF is attached only while {@code attachPdfToEmail} is on, and only the
 * recipient tenant's own document is ever attached.
 */
class DocumentMailIntegrationTest extends AbstractDocumentIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired TemplateEngine templates;
    @Autowired BillingSettingsService settings;
    @Autowired DocumentMailAttachments attachments;

    private final List<MailMessage> sent = new CopyOnWriteArrayList<>();
    private Seed a;
    private Seed b;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billmail");
        clockAt("2026-12-01T10:00:00Z");
        sent.clear();
        exec("UPDATE master.tenants SET display_name = ? WHERE slug IN ('billmail', 'billmailb')", "<b>Evil</b> & \"Shop\"\r\nBcc: evil@x.example");
        a = seed("billmail", 39900);
        b = seed("billmailb", 14900);
    }

    private BillingOutboxDrainer drainer() {
        MailTransport t = sent::add;
        return new BillingOutboxDrainer(jdbc, new BillingMailService(t, templates, "billing@platform.test"), settings, attachments);
    }

    @Test
    void oneMailPerDocument_toTheOwnerOnly_theTemplateEscapesEverything_theSubjectHasNoControlCharacters() {
        assertThat(drainer().drain(50)).isEqualTo(4);
        assertThat(sent).hasSize(4);
        for (MailMessage m : sent) {
            assertThat(m.to()).isIn(a.owner(), b.owner());
            assertThat(m.subject()).doesNotContain("\r").doesNotContain("\n").matches("(Invoice|Receipt) (SUB|REC)-2026-00000[12] available - .*");
            assertThat(m.html()).doesNotContain("<b>Evil</b>").contains("&lt;b&gt;Evil&lt;/b&gt;").doesNotContain("Bcc: evil@x.example\r");
            assertThat(m.attachments()).as("no PDF by default (O18)").isEmpty();
        }
        assertThat(sent.stream().map(MailMessage::subject).filter(s -> s.startsWith("Invoice SUB-2026-000001")).count()).isEqualTo(1);
        assertThat(sent.stream().map(MailMessage::subject).filter(s -> s.startsWith("Receipt REC-2026-000001")).count()).isEqualTo(1);
        assertThat(drainer().drain(50)).as("delivered once").isZero();
    }

    @Test
    void theLinkIsTheMemberBillingPage_onTheTenantsOwnHost_neverARequestValue() {
        String url = string("SELECT payload->>'billingUrl' FROM master.billing_outbox WHERE dedupe_key = ?", "invoice-available:" + a.invoiceId());
        if (url != null) {
            assertThat(url).endsWith("/admin/settings/billing").contains("billmail.").doesNotContain("?").doesNotContain("token");
        }
        drainer().drain(50);
        assertThat(sent.stream().filter(m -> m.to().equals(a.owner())).findFirst().orElseThrow().html()).doesNotContain("token").doesNotContain("Authorization");
    }

    @Test
    void withAttachPdfToEmailOn_theDocumentPdfIsAttached_renderedAtSendTime_withTheSanitisedName() throws Exception {
        exec("UPDATE master.billing_settings SET attach_pdf_to_email = TRUE");
        drainer().drain(50);
        assertThat(sent).hasSize(4);
        for (MailMessage m : sent) {
            assertThat(m.attachments()).hasSize(1);
            var att = m.attachments().get(0);
            assertThat(att.contentType()).isEqualTo("application/pdf");
            assertThat(att.filename()).matches("(SUB|REC)-2026-00000[12]\\.pdf");
            try (var d = Loader.loadPDF(att.content())) {
                String text = new PDFTextStripper().getText(d);
                assertThat(text).contains(att.filename().replace(".pdf", ""));
                assertThat(text).doesNotContain("14900").contains(m.to().equals(a.owner()) ? "GHS 399.00" : "GHS 149.00");
            }
        }
    }

    @Test
    void anAttachmentIsNeverAnotherTenantsDocument_orForAnotherKind() {
        exec("UPDATE master.billing_settings SET attach_pdf_to_email = TRUE");
        String foreignNumber = string("SELECT number FROM master.billing_documents WHERE id = ?", b.invoiceId());
        assertThat(attachments.attachmentsFor("INVOICE_AVAILABLE", a.tenantId(), java.util.Map.of("invoiceNumber", foreignNumber))).isEmpty();
        assertThat(attachments.attachmentsFor("INVOICE_AVAILABLE", b.tenantId(), java.util.Map.of("invoiceNumber", foreignNumber))).hasSize(1);
        assertThat(attachments.attachmentsFor("PAYMENT_SUCCEEDED", b.tenantId(), java.util.Map.of("invoiceNumber", foreignNumber))).isEmpty();
        assertThat(attachments.attachmentsFor("INVOICE_AVAILABLE", b.tenantId(), java.util.Map.of("invoiceNumber", "SUB-9999-999999"))).isEmpty();
        assertThat(attachments.attachmentsFor("INVOICE_AVAILABLE", b.tenantId(), java.util.Map.of())).isEmpty();
    }

    @Test
    void theEmailSwitchSuppressesOnlyTheMail_theDocumentStillExists() {
        exec("UPDATE master.billing_settings SET email_enabled = jsonb_set(email_enabled, '{INVOICE_AVAILABLE}', 'false')");
        drainer().drain(50);
        assertThat(sent).isEmpty();
        assertThat(documents("tenant_id = ?", a.tenantId())).isEqualTo(2);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE status = 'DONE'")).isEqualTo(4);
    }

    @Test
    void aResendIsANewMail_withTheSamePdfRule() throws Exception {
        drainer().drain(50);
        sent.clear();
        exec("UPDATE master.billing_settings SET attach_pdf_to_email = TRUE");
        assertThat(as(a.t(), adminCookie(a.t()), org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(MEMBER + "/documents/" + a.invoiceId() + "/resend")).getStatus()).isEqualTo(202);
        assertThat(drainer().drain(50)).isEqualTo(1);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).attachments()).hasSize(1);
        assertThat(sent.get(0).to()).isEqualTo(a.owner());
    }
}
