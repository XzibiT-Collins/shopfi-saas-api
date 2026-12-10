package com.app.platform.billing.outbox;

import com.app.config.brand.BrandProperties;
import com.app.notification.MailMessage;
import com.app.notification.PlainText;
import com.app.notification.MailTransport;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

import com.app.notification.MailAttachment;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Renders and sends one billing notification through {@link MailTransport} (billing.md 16.1). Thymeleaf {@code th:text}
 * only (everything is escaped); the subject is built from the kind with every control character stripped from variables, so
 * a member-controlled value can never inject a header. The recipient address is passed in and never logged here.
 */
@Service
public class BillingMailService {

    private final MailTransport transport;
    private final TemplateEngine templates;
    private final String from;
    private final String appName;

    public BillingMailService(MailTransport transport, TemplateEngine templates,
                              @Value("${app.admin.email:no-reply@localhost}") String from, BrandProperties brand) {
        this.transport = transport;
        this.templates = templates;
        this.from = from;
        this.appName = brand.name();
    }

    public void send(String kind, String to, Map<String, String> variables) {
        send(kind, to, variables, List.of());
    }

    /** As {@link #send(String, String, Map)} with attached files (BILL-05: the document PDF when {@code attachPdfToEmail} is on). */
    public void send(String kind, String to, Map<String, String> variables, List<MailAttachment> attachments) {
        Map<String, String> clean = new LinkedHashMap<>();
        variables.forEach((k, v) -> clean.put(k, stripControl(v)));
        String subject = "true".equals(clean.get("underReview")) && kind.equals("PAYMENT_FAILED")
                ? subject("PAYMENT_UNDER_REVIEW", clean.get("shopName"), null, null)
                : "FIRST_PAYMENT_REQUIRED".equals(kind) && "PLAN_CHANGED_TO_PAID".equals(clean.get("reason"))
                ? subject("FIRST_PAYMENT_REQUIRED_PLAN_CHANGED", clean.get("shopName"), null, null) // PLAN-08f: the store already existed
                : subject(kind, clean.get("shopName"), clean.get("documentType"), clean.get("invoiceNumber"));
        BillingNotices.Notice notice = BillingNotices.of(kind, clean);
        Context ctx = new Context();
        ctx.setVariable("brandName", appName); // a platform e-mail to the store's owner (BRAND-01): APP_NAME
        ctx.setVariable("subject", subject);
        ctx.setVariable("vars", clean);
        ctx.setVariable("explanation", explanation(kind, clean));
        ctx.setVariable("notice", notice);
        ctx.setVariable("preheader", preheader(notice));
        ctx.setVariable("ctaUrl", absoluteUrl(clean.get("billingUrl")));
        String html = templates.process("billing-notification", ctx);
        transport.send(new MailMessage(from, to, subject, html, attachments, null, PlainText.fromHtml(html)));
    }

    /** EMAIL-01: the inbox preview line: the highlighted fact, else the first sentence of the body. */
    private static String preheader(BillingNotices.Notice n) {
        if (n.highlightValue() != null && n.highlightLabel() != null) {
            return n.highlightLabel() + ": " + n.highlightValue() + ". " + n.intro();
        }
        return n.intro();
    }

    /** Only an absolute http(s) address becomes a button; a bare path cannot be opened from a mail client. */
    static String absoluteUrl(String url) {
        if (url == null) {
            return null;
        }
        String u = url.strip();
        return u.startsWith("https://") || u.startsWith("http://") ? u : null;
    }

    static String subject(String kind, String shopName) {
        return subject(kind, shopName, null, null);
    }

    static String subject(String kind, String shopName, String documentType, String number) {
        String base = switch (kind) {
            case "INVOICE_AVAILABLE" -> (documentLabel(documentType)) + (number == null || number.isBlank() ? " available" : " " + number + " available");
            case "PAYMENT_SUCCEEDED" -> "Payment received";
            case "PAYMENT_FAILED" -> "Payment failed";
            case "RETRY_SCHEDULED" -> "Payment failed again - we will retry";
            case "GRACE_REMINDER" -> "Reminder: your payment is overdue";
            case "GRACE_ENDING" -> "Your grace period ends soon";
            case "SUBSCRIPTION_ENDED" -> "Your subscription has ended";
            case "ACCESS_RESTRICTED" -> "Your plan is now read-only";
            case "ACCESS_RESTORED" -> "Access restored";
            case "TRIAL_REMINDER" -> "Your free trial ends soon";
            case "TRIAL_ENDS_TODAY" -> "Your free trial ends today";
            case "TRIAL_ENDED" -> "Your free trial has ended";
            case "FIRST_PAYMENT_REQUIRED" -> "Complete your payment to open your store";
            case "FIRST_PAYMENT_REQUIRED_PLAN_CHANGED" -> "Your store moved to a paid plan: complete your payment to reopen it";
            case "TRIAL_NOT_GRANTED" -> "Your subscription has started"; // rows queued before PLAN-07a still drain with their subject
            case "GRACE_STARTED" -> "Action needed: add a payment card";
            case "UPGRADE_APPLIED" -> "Your plan was upgraded";
            case "DOWNGRADE_SCHEDULED" -> "Your plan change is scheduled";
            case "DOWNGRADE_APPLIED" -> "Your plan has changed";
            case "CANCELLATION_SCHEDULED" -> "Your subscription will not renew";
            case "CANCELLATION_REVERSED" -> "Your subscription will continue";
            case "PRICE_CHANGE_NOTICE" -> "Your plan price is changing";
            case "CARD_EXPIRING" -> "Your payment card expires soon";
            case "CARD_UPDATED" -> "Your payment card was updated";
            case "PAYMENT_UNDER_REVIEW" -> "Your payment is under review - no action needed";
            case "REFUND_ISSUED" -> "Your refund was issued";
            case "COMPLIMENTARY_STARTED" -> "Your complimentary plan has started";
            case "COMPLIMENTARY_ENDED" -> "Your complimentary plan has ended";
            default -> "Subscription update (" + kind.toLowerCase(java.util.Locale.ROOT).replace('_', ' ') + ")";
        };
        return shopName == null || shopName.isBlank() ? base : base + " - " + shopName;
    }

    /**
     * PLAN-07a review L5: the sentence that says WHY, for the kinds whose cause is a variable. FIRST_PAYMENT_REQUIRED (16.2): the
     * {@code reason} TRIAL_ALREADY_USED or NO_TRIAL_ON_PLAN, or (PLAN-08f) PLAN_CHANGED_TO_PAID. Null for every other kind (the template then shows nothing).
     */
    static String explanation(String kind, Map<String, String> vars) {
        if (!"FIRST_PAYMENT_REQUIRED".equals(kind)) {
            return null;
        }
        return switch (vars.getOrDefault("reason", "")) {
            case "TRIAL_ALREADY_USED" -> "A free trial was already used with this e-mail address or card, so your store opens after its first "
                    + "payment. Your store has been created and is waiting for you: sign in and complete your payment to open it.";
            case "NO_TRIAL_ON_PLAN" -> "Your plan does not include a free trial, so your store opens after its first payment. Your store has "
                    + "been created and is waiting for you: sign in and complete your payment to open it.";
            case "PLAN_CHANGED_TO_PAID" -> "Your store has been moved from a free plan to a paid plan, so it is locked until its first payment "
                    + "on the new plan. Your data is safe: sign in and complete your payment to reopen your store.";
            default -> "Your store has been created and opens after its first payment: sign in and complete your payment to open it.";
        };
    }

    private static String documentLabel(String type) {
        return switch (type == null ? "" : type) {
            case "RECEIPT" -> "Receipt";
            case "CREDIT_NOTE" -> "Credit note";
            default -> "Invoice";
        };
    }

    /** Removes every ISO control character (CR, LF, tabs, NUL ...) and the Unicode line / paragraph separators. */
    static String stripControl(String s) {
        if (s == null) {
            return null;
        }
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().filter(c -> !Character.isISOControl(c) && c != 0x2028 && c != 0x2029).forEach(b::appendCodePoint);
        return b.toString();
    }
}
