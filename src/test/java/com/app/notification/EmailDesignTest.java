package com.app.notification;

import com.app.enums.OrderProcessingStatus;
import com.app.platform.billing.outbox.BillingMailService;
import com.app.platform.service.OnboardingProperties;
import com.app.tenancy.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.app.notification.EmailSamples.APP;
import static com.app.notification.EmailSamples.CODE;
import static com.app.notification.EmailSamples.STORE;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * EMAIL-01: every e-mail is rendered with the real templates: the shared layout rules, no empty labels, no retired brand
 * word, a text part, codes that devices can pick up, and a distinct template per e-mail / status / billing kind.
 */
class EmailDesignTest {

    /** BRAND-01's retired names (stored encoded, like BrandGuardTest), plus the old test brand. */
    private static final List<String> RETIRED = List.of("c2hvcGZp", "cGVyZnVtZQ==", "QnJhbmR0ZXN0").stream()
            .map(b -> new String(Base64.getDecoder().decode(b), StandardCharsets.UTF_8)).toList();
    private static final Pattern EMPTY_ELEMENT = Pattern.compile("<(p|h1|h2|td|a)(\\s[^>]*)?>\\s*</\\1>");
    private static final Pattern BRAND_MARKER = Pattern.compile("data-brand=\"(header|footer)\"[^>]*>([^<]*)<");

    private final List<MailMessage> sent = new ArrayList<>();

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    private MailMessage send(EmailSamples.Sample sample) {
        int before = sent.size();
        sample.send().accept(EmailSamples.service(sent));
        TenantContext.clear();
        assertThat(sent).as(sample.name() + ": one mail").hasSize(before + 1);
        return sent.get(before);
    }

    private MailMessage sendBilling(EmailSamples.BillingSample sample) {
        int before = sent.size();
        BillingMailService billing = EmailSamples.billing(sent);
        billing.send(sample.kind(), "owner@shop.test", sample.vars());
        assertThat(sent).hasSize(before + 1);
        return sent.get(before);
    }

    /** The shared layout rules, for any rendered e-mail. */
    private static void assertLayout(String name, MailMessage m) {
        String html = m.html();
        assertThat(html).as(name).startsWith("<!DOCTYPE html>").contains("<html lang=\"en\"").contains("role=\"presentation\"")
                .contains("max-width:640px").contains("background-color:#FAF9F6").contains("border-radius:16px")
                .contains("No reply is required.").contains("All rights reserved.");
        assertThat(html).as(name + ": no images, SVG, scripts or external resources")
                .doesNotContain("<img").doesNotContain("<svg").doesNotContain("<script").doesNotContain("src=")
                .doesNotContain("<link").doesNotContain("@import").doesNotContain("url(");
        assertThat(html).as(name + ": the hidden preheader comes first in the body").containsPattern("<body[^>]*>\\s*<div data-text=\"\" style=\"display:none;");
        Matcher empty = EMPTY_ELEMENT.matcher(html);
        assertThat(empty.find()).as(name + ": an empty label or value: " + (empty.find(0) ? empty.group() : "")).isFalse();
        assertThat(html).as(name).doesNotContain(">null<").doesNotContain("${").doesNotContain("[[").doesNotContainPattern("\\sth:[a-z]");
        String lower = html.toLowerCase(Locale.ROOT) + " " + m.subject().toLowerCase(Locale.ROOT);
        for (String retired : RETIRED) {
            assertThat(lower).as(name + ": no retired brand word").doesNotContain(retired.toLowerCase(Locale.ROOT));
        }
        assertThat(m.text()).as(name + ": a plain-text part").isNotBlank().doesNotContain("<").doesNotContain("null")
                .doesNotContain("{").contains("All rights reserved.");
        // palette: only the design tokens and the one violet tint
        Matcher colours = Pattern.compile("#[0-9A-Fa-f]{6}\\b").matcher(html);
        Set<String> allowed = Set.of("#7052E8", "#6046BA", "#FAF9F6", "#FFFFFF", "#EEEBE5", "#E3E0E8", "#22212A", "#716E7B", "#EFEBFD");
        while (colours.find()) {
            assertThat(allowed).as(name + ": colour " + colours.group()).contains(colours.group().toUpperCase(Locale.ROOT));
        }
    }

    private static List<String> markers(String html) {
        List<String> out = new ArrayList<>();
        Matcher m = BRAND_MARKER.matcher(html);
        while (m.find()) {
            out.add(m.group(2));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------ every e-mail

    @Test
    void everyServiceMail_followsTheLayout_andIsBrandedRight() {
        Set<String> platform = Set.of("admin-payment-received", "admin-new-order", "code-owner-signup");
        for (EmailSamples.Sample sample : EmailSamples.serviceSamples()) {
            MailMessage m = send(sample);
            assertLayout(sample.name(), m);
            String brand = platform.contains(sample.name()) ? APP : STORE;
            assertThat(markers(m.html())).as(sample.name() + ": header and footer name").containsExactly(brand, brand);
            assertThat(m.fromName()).as(sample.name()).isEqualTo(platform.contains(sample.name()) ? null : STORE);
            if (!platform.contains(sample.name())) {
                assertThat(m.html() + m.subject() + m.text()).as(sample.name() + ": never APP_NAME in a store mail").doesNotContain(APP);
            }
        }
    }

    @Test
    void everyMail_hasItsOwnSubjectAndHeadline() {
        Map<String, String> headlineBySample = new LinkedHashMap<>();
        Set<String> subjects = new HashSet<>();
        for (EmailSamples.Sample sample : EmailSamples.serviceSamples()) {
            MailMessage m = send(sample);
            Matcher h1 = Pattern.compile("<h1[^>]*>([^<]+)</h1>").matcher(m.html());
            assertThat(h1.find()).as(sample.name() + " has a headline").isTrue();
            headlineBySample.put(sample.name(), h1.group(1));
            subjects.add(m.subject());
        }
        // the two codes of the same purpose share the headline on purpose ("Let's make sure it's you."), every other mail is its own
        assertThat(new HashSet<>(headlineBySample.values())).hasSize(headlineBySample.size() - 1);
        assertThat(subjects).hasSize(headlineBySample.size());
    }

    // ------------------------------------------------------------------------------------------ codes

    @Test
    void codeMails_subjectStartsWithTheCode_andNameWhatItIsFor() {
        EmailServiceImpl s = EmailSamples.service(sent);
        s.sendOtpEmail("ama@buyer.test", CODE, EmailSamples.SLUG, OtpPurpose.VERIFY_EMAIL);
        s.sendOtpEmail("ama@buyer.test", CODE, EmailSamples.SLUG, OtpPurpose.SIGN_IN);
        s.sendOwnerSignupOtpEmail("owner@shop.test", CODE);
        assertThat(sent).extracting(MailMessage::subject).containsExactly(
                CODE + " is your " + STORE + " verification code",
                CODE + " is your " + STORE + " sign-in code",
                CODE + " is your " + APP + " verification code");
    }

    @Test
    void theCode_isOneContiguousSelectableRun_inThePreheaderTheBodyAndTheTextPart() {
        EmailServiceImpl s = EmailSamples.service(sent);
        s.sendOtpEmail("ama@buyer.test", CODE, EmailSamples.SLUG, OtpPurpose.VERIFY_EMAIL);
        s.sendOtpEmail("ama@buyer.test", CODE, EmailSamples.SLUG, OtpPurpose.SIGN_IN);
        s.sendOwnerSignupOtpEmail("owner@shop.test", CODE);
        for (MailMessage m : sent) {
            String html = m.html();
            // the big code: one element holding exactly the six digits (letter-spacing makes the gaps, no spaces or cells)
            assertThat(html).containsPattern("class=\"e-code\"[^>]*letter-spacing:8px[^>]*>" + CODE + "</p>");
            assertThat(html).containsPattern("user-select:all");
            assertThat(html).doesNotContain("482 916").doesNotContain("482&nbsp;916").doesNotContainPattern(">4<|>8<|>2<|>9<|>1<|>6<");
            // the preheader starts with the code
            assertThat(html).containsPattern("display:none;[^>]*>" + CODE + " is your (verification|sign-in) code");
            // what the integration control server (and a code picker) reads: the first ">dddddd<" is the code
            Matcher six = Pattern.compile(">\\s*(\\d{6})\\s*<").matcher(html);
            assertThat(six.find()).isTrue();
            assertThat(six.group(1)).isEqualTo(CODE);
            assertThat(m.text()).contains("Your verification code is " + CODE).contains("Keep this code to yourself.");
        }
    }

    @Test
    void theValidityIsTheConfiguredOne() {
        EmailServiceImpl s = EmailSamples.service(sent);
        s.sendOtpEmail("ama@buyer.test", CODE, EmailSamples.SLUG, OtpPurpose.VERIFY_EMAIL);
        assertThat(sent.get(0).html()).contains("Valid for " + com.app.service.OtpServiceImpl.LOGIN_OTP_EXPIRATION_MINUTES + " minutes");
        OnboardingProperties onboarding = new OnboardingProperties();
        onboarding.setOtpValidMinutes(17);
        EmailSamples.service(sent, onboarding).sendOwnerSignupOtpEmail("owner@shop.test", CODE);
        assertThat(sent.get(1).html()).contains("Valid for 17 minutes").contains("Keep this code to yourself.");
        assertThat(sent.get(1).text()).contains("valid for 17 minutes");
        EmailSamples.service(sent).sendForgotPasswordEmail("ama@buyer.test", "Ama", "tok", EmailSamples.SLUG);
        assertThat(sent.get(2).html()).contains("Valid for " + com.app.service.OtpServiceImpl.RESET_PASSWORD_TOKEN_EXPIRATION_MINUTES + " minutes");
    }

    @Test
    void theTwoStorePurposes_sayDifferentThings() {
        EmailServiceImpl s = EmailSamples.service(sent);
        s.sendOtpEmail("ama@buyer.test", CODE, EmailSamples.SLUG, OtpPurpose.VERIFY_EMAIL);
        s.sendOtpEmail("ama@buyer.test", CODE, EmailSamples.SLUG, OtpPurpose.SIGN_IN);
        assertThat(sent.get(0).text()).contains("verify your email address").doesNotContain("signing in");
        assertThat(sent.get(1).text()).contains("finish signing in").doesNotContain("verify your email address");
    }

    // ------------------------------------------------------------------------------------------ order status

    @Test
    void everyOrderStatus_hasItsOwnWording_andAStripOnlyWhileTheOrderIsOpen() {
        Map<OrderProcessingStatus, List<String>> strips = new LinkedHashMap<>();
        for (OrderProcessingStatus st : OrderProcessingStatus.values()) {
            EmailSamples.service(sent).notifyCustomerOnOrderStatusChange(EmailSamples.status(st));
            MailMessage m = sent.get(sent.size() - 1);
            assertThat(m.subject()).contains("PB-20261209-K7Q2M");
            assertThat(m.html()).contains("href=\"https://acme.example.test/account/orders/PB-20261209-K7Q2M\"").contains("Order #PB-20261209-K7Q2M");
            List<String> steps = new ArrayList<>();
            Matcher step = Pattern.compile("data-step=\"(\\w+)\"").matcher(m.html());
            while (step.find()) {
                steps.add(step.group(1));
            }
            strips.put(st, steps);
        }
        assertThat(strips.get(OrderProcessingStatus.PENDING)).containsExactly("current", "todo", "todo", "todo");
        assertThat(strips.get(OrderProcessingStatus.PACKING)).containsExactly("done", "current", "todo", "todo");
        assertThat(strips.get(OrderProcessingStatus.OUT_FOR_DELIVERY)).containsExactly("done", "done", "current", "todo");
        assertThat(strips.get(OrderProcessingStatus.DELIVERED)).containsExactly("done", "done", "done", "current");
        assertThat(strips.get(OrderProcessingStatus.CANCELLED)).isEmpty();
        assertThat(strips.get(OrderProcessingStatus.RETURNED)).isEmpty();
        assertThat(sent).extracting(MailMessage::subject).doesNotHaveDuplicates();
        assertThat(sent.get(2).html()).contains("Good things are on their way.").contains("Out for delivery");
        assertThat(sent.get(2).text()).contains("Progress: Placed, Packing, On its way (now), Delivered");
        // no tracking number or delivery estimate: the order has none
        assertThat(sent).allSatisfy(m -> assertThat(m.html().toLowerCase(Locale.ROOT)).doesNotContain("tracking").doesNotContain("estimated"));
    }

    // ------------------------------------------------------------------------------------------ receipt / admin

    @Test
    void theReceipt_listsTheItemsAndTotals_andLinksToTheOrder() {
        send(EmailSamples.serviceSamples().get(0));
        MailMessage m = sent.get(0);
        assertThat(m.html()).contains("Ceramic cup, oat").contains("Quantity 2 · GHS 24.00 each").contains("GHS 48.00")
                .contains("Subtotal").contains("GHS 83.50").contains("- GHS 8.35").contains("Tax").contains("GHS 3.84")
                .contains("Total paid").contains("GHS 78.99").contains("12 Independence Avenue").contains("Accra")
                .contains("https://acme.example.test/account/orders/PB-20261209-K7Q2M");
        assertThat(m.text()).contains("Subtotal  GHS 83.50").contains("View your order: https://acme.example.test/account/orders/PB-20261209-K7Q2M");
    }

    @Test
    void theAdminMails_linkToTheStoresOrderPage() {
        List<EmailSamples.Sample> samples = EmailSamples.serviceSamples();
        send(samples.get(1));
        send(samples.get(2));
        assertThat(sent).allSatisfy(m -> assertThat(m.html()).contains("https://acme.example.test/admin/orders/PB-20261209-K7Q2M"));
        assertThat(sent.get(0).html()).contains("PAY-7F3K9").contains("T685204417").contains("ama@buyer.test");
        assertThat(sent.get(1).html()).contains("Ama Mensah").contains("Placed on 9 December 2026, 10:00");
    }

    @Test
    void aStoreWithoutAnOrigin_getsNoButtonsAndNoFooterLink() {
        com.app.tenancy.TenantContext.clear();
        EmailServiceImpl s = new EmailServiceImpl(sent::add, EmailTemplatesBrandTest.engine(), null, "admin@shop.test",
                com.app.support.TestLinkBuilders.linkBuilder("example.test", "https://frontend.example.com/reset-password"),
                new com.app.config.brand.BrandProperties(APP), com.app.support.TestStoreNames.resolver(Map.of("nowhere", "Nowhere Shop")));
        s.notifyCustomerOnOrderStatusChange(new com.app.events.OrderStatusChangeEvent("PB-2", "a@b.test", OrderProcessingStatus.PACKING, "nowhere"));
        assertThat(sent.get(0).html()).doesNotContain("View your order").doesNotContain("Visit Nowhere Shop").contains("Nowhere Shop");
        assertLayout("no origin", sent.get(0));
    }

    // ------------------------------------------------------------------------------------------ billing

    @Test
    void everyBillingKind_hasASample() {
        assertThat(EmailSamples.coversEveryKind()).isTrue();
    }

    @Test
    void everyBillingKind_followsTheLayout_isPlatformBranded_andHasItsOwnHeadline() {
        Map<String, String> headlines = new LinkedHashMap<>();
        for (EmailSamples.BillingSample sample : EmailSamples.billingSamples()) {
            MailMessage m = sendBilling(sample);
            assertLayout(sample.name(), m);
            assertThat(markers(m.html())).as(sample.name()).containsExactly(APP, APP);
            assertThat(m.html()).as(sample.name()).contains(STORE);
            Matcher h1 = Pattern.compile("<h1[^>]*>([^<]+)</h1>").matcher(m.html());
            assertThat(h1.find()).isTrue();
            headlines.put(sample.name(), h1.group(1));
            assertThat(m.html()).as(sample.name() + ": the billing button").contains("href=\"https://acme.example.test/admin/settings/billing\"");
            assertThat(m.text()).as(sample.name()).contains("https://acme.example.test/admin/settings/billing");
            assertThat(m.html()).as(sample.name() + ": dates are calendar dates, never ISO instants").doesNotContainPattern("\\d{4}-\\d{2}-\\d{2}T");
        }
        assertThat(new HashSet<>(headlines.values())).as(headlines.toString()).hasSize(headlines.size());
    }

    @Test
    void billing_highlightsTheKeyFact() {
        Map<String, String> expected = Map.of(
                "TRIAL_REMINDER", "12 December 2026",
                "PAYMENT_SUCCEEDED", "GHS 199.00",
                "PAYMENT_FAILED", "11 December 2026",
                "CARD_EXPIRING", "12/2026",
                "DOWNGRADE_SCHEDULED", "9 January 2027",
                "INVOICE_AVAILABLE", "SUB-2026-000042",
                "PRICE_CHANGE_NOTICE", "GHS 229.00",
                "UPGRADE_APPLIED", "Scale");
        for (EmailSamples.BillingSample sample : EmailSamples.billingSamples()) {
            if (!expected.containsKey(sample.name())) {
                continue;
            }
            String html = sendBilling(sample).html();
            assertThat(html).as(sample.name()).containsPattern("font-size:24px;[^>]*>" + Pattern.quote(expected.get(sample.name())) + "</p>");
        }
    }

    @Test
    void billing_aBarePathIsNoButton_andAMissingValueIsNoLabel() {
        MailMessage m = sendBilling(new EmailSamples.BillingSample("bare", "GRACE_STARTED",
                Map.of("shopName", STORE, "billingUrl", "/admin/settings/billing", "graceEndsAt", "null")));
        assertThat(m.html()).doesNotContain("href=\"/admin").contains("open Settings, then Billing").doesNotContain("Add a card by");
        assertLayout("bare", m);
        MailMessage bare = sendBilling(new EmailSamples.BillingSample("nothing", "CANCELLATION_SCHEDULED", Map.of()));
        assertLayout("nothing", bare);
        assertThat(bare.html()).contains("your store").doesNotContain("Access until");
    }
}
