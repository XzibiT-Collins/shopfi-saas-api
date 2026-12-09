package com.app.platform.billing.outbox;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * EMAIL-01: the wording of every billing notification (billing.md 16): eyebrow, icon, headline, body, the one highlighted
 * fact (amount, date, card or plan), extra rows and the button label. Built only from the variables the outbox row really
 * carries (see the {@code outbox.enqueue} callers): a missing value is left out, never shown as an empty label. Dates are
 * the ISO instants of the payload, shown as calendar dates in UTC (the platform bills in GHS, Ghana is on UTC).
 */
public final class BillingNotices {

    /** One extra fact under the panel. */
    public record Row(String label, String value) {
    }

    /**
     * @param highlightValue null when the kind has no single fact to highlight (no panel then)
     * @param ctaLabel       the button to the billing page, null when the mail needs none
     */
    public record Notice(String eyebrow, String glyph, String headline, String intro, String highlightLabel, String highlightValue,
                         String highlightHelper, List<Row> rows, String ctaLabel, String closing) {
    }

    static final String CHECK = "✓";
    static final String ALERT = "!";
    static final String INFO = "i";
    static final String CYCLE = "↻";
    static final String BACK = "↺";
    static final String STAR = "★";
    static final String CROSS = "×";

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);

    private BillingNotices() {
    }

    public static Notice of(String kind, Map<String, String> variables) {
        V v = new V(variables);
        String shop = v.has("shopName") ? v.get("shopName") : "your store";
        String shopStart = v.has("shopName") ? shop : "Your store"; // at the start of a sentence
        String plan = v.get("planName");
        String amount = money(v.get("amount"));
        String card = card(v.get("cardBrand"), v.get("cardLast4"));
        List<Row> rows = new ArrayList<>();
        return switch (kind) {
            case "TRIAL_REMINDER", "TRIAL_ENDS_TODAY" -> {
                boolean today = kind.equals("TRIAL_ENDS_TODAY");
                String days = v.get("daysLeft");
                String headline = today ? "Your free trial ends today"
                        : days == null || days.equals("0") ? "Your free trial ends soon"
                        : "Your free trial ends in " + days + (days.equals("1") ? " day" : " days");
                if (plan != null) {
                    rows.add(new Row("Plan", plan));
                }
                String helper = amount != null && card != null
                        ? "Your first payment of " + amount + " will be taken from your " + card + " when the trial ends."
                        : amount != null ? "After the trial the plan costs " + amount + ". Add a payment card so your store stays open."
                        : "Add a payment card so your store stays open after the trial.";
                yield new Notice("Free trial", INFO, headline,
                        "Your free trial" + (plan != null ? " of the " + plan + " plan" : "") + " for " + shop
                                + (today ? " ends today." : " is coming to an end."),
                        "Trial ends", date(v.get("trialEndsAt")), helper, rows, "Review billing", null);
            }
            case "TRIAL_ENDED" -> new Notice("Free trial", INFO, "Your free trial has ended",
                    "The free trial for " + shop + " has ended. Open your billing page to see your plan and what happens next.",
                    "Trial ended", date(v.get("trialEndsAt")), null, rows, "Open billing", null);
            case "PAYMENT_SUCCEEDED" -> new Notice("Payment receipt", CHECK, "Payment received. Thank you!",
                    "We have received your payment for " + shop + ". Your invoice will be on your billing page.",
                    "Amount paid", amount, plan != null ? plan + " plan" : null, rows, "View billing", null);
            case "PAYMENT_FAILED" -> {
                if ("true".equals(v.get("underReview"))) {
                    yield new Notice("Billing", INFO, "Your payment is being reviewed",
                            "We received your payment for " + shop + " and it needs a quick check on our side. There is nothing you need to do.",
                            "Amount", amount, "No action needed", rows, "View billing", null);
                }
                String next = date(v.get("nextRetryAt"));
                String grace = date(v.get("graceEndsAt"));
                if (next != null && grace != null) {
                    rows.add(new Row("Keep full access by paying before", grace));
                }
                yield new Notice("Action needed", ALERT, "We couldn’t take your payment",
                        "Your payment" + (amount != null ? " of " + amount : "") + " for " + shop + " did not go through"
                                + (card != null ? " on your " + card : "") + ". Please check your card or add another one.",
                        next != null ? "Next attempt" : grace != null ? "Pay by" : "Amount due",
                        next != null ? next : grace != null ? grace : amount,
                        next != null ? "We will try again automatically. Update your card before then if needed."
                                : grace != null ? "After this date your store becomes read-only until it is paid." : null,
                        rows, "Update payment method", null);
            }
            case "RETRY_SCHEDULED" -> {
                String grace = date(v.get("graceEndsAt"));
                if (amount != null) {
                    rows.add(new Row("Amount due", amount));
                }
                yield new Notice("Action needed", CYCLE, "Your payment failed again",
                        "We tried " + (card != null ? "your " + card : "your card") + " again for " + shop + ", but the payment did not go through.",
                        "Next attempt", date(v.get("nextRetryAt")),
                        grace != null ? "Update your card before " + grace + " to keep full access." : "Update your card before then to avoid an interruption.",
                        rows, "Update payment method", null);
            }
            case "GRACE_STARTED" -> new Notice("Action needed", ALERT, "Add a payment card to keep your store open",
                    "There is no payment card on file for " + shop + ", so we could not start your paid plan. Add a card to keep it running.",
                    "Add a card by", date(v.get("graceEndsAt")), "After this date your store becomes read-only until a card is added.",
                    rows, "Add a payment card", null);
            case "GRACE_REMINDER", "GRACE_ENDING" -> {
                boolean ending = kind.equals("GRACE_ENDING");
                String next = date(v.get("nextRetryAt"));
                if (amount != null) {
                    rows.add(new Row("Amount due", amount));
                }
                if (next != null) {
                    rows.add(new Row("Next automatic attempt", next));
                }
                yield new Notice("Action needed", ALERT, ending ? "Your grace period ends soon" : "Your payment is still overdue",
                        (ending ? "Your grace period for " + shop + " is almost over." : "We still have not been able to collect your payment for " + shop + ".")
                                + " Pay now to keep full access to your store.",
                        "Grace period ends", date(v.get("graceEndsAt")), "After this date your store becomes read-only until it is paid.",
                        rows, "Update payment method", null);
            }
            case "ACCESS_RESTRICTED" -> new Notice("Account status", ALERT, "Your store is now read-only",
                    shop + " is in read-only mode. Your data is safe, but changes are paused. Open your billing page to see what is needed to restore full access.",
                    amount != null ? "Amount due" : "Access", amount != null ? amount : "Read-only", null, rows, "Go to billing", null);
            case "ACCESS_RESTORED" -> new Notice("Account status", CHECK, "Full access is back",
                    "Thank you for your payment. " + shopStart + " has full access again.",
                    "Amount paid", amount, plan != null ? plan + " plan" : null, rows, "View billing", null);
            case "RENEWAL_REMINDER" -> new Notice("Subscription", CYCLE, "Your subscription renews soon",
                    "The subscription for " + shop + " renews soon. No action is needed if your payment card is up to date.",
                    amount != null ? "Renewal amount" : "Renews on", amount != null ? amount : date(v.get("effectiveAt")),
                    plan != null ? plan + " plan" : null, rows, "Review billing", null);
            case "UPGRADE_APPLIED" -> new Notice("Plan change", STAR, "Your plan was upgraded",
                    shopStart + " is now on the " + (plan != null ? plan : "new") + " plan. Its extra features are ready to use.",
                    "New plan", plan, amount != null ? "Charged for this change: " + amount : null, rows, "View billing", null);
            case "DOWNGRADE_SCHEDULED" -> {
                if (plan != null) {
                    rows.add(new Row("New plan", plan + interval(v.get("interval"), true)));
                }
                yield new Notice("Plan change", CYCLE, "Your plan change is scheduled",
                        shopStart + " will move to the " + (plan != null ? plan : "new") + " plan at the end of the current billing period. "
                                + "You keep your current plan until then.",
                        "Changes on", date(v.get("effectiveAt")), null, rows, "View billing", null);
            }
            case "DOWNGRADE_APPLIED" -> new Notice("Plan change", CYCLE, "Your plan has changed",
                    shopStart + " is now on the " + (plan != null ? plan : "new") + " plan.",
                    "New plan", plan, amount != null ? amount + interval(v.get("interval"), false) : null, rows, "View billing", null);
            case "CANCELLATION_SCHEDULED" -> {
                String until = date(v.get("effectiveAt"));
                yield new Notice("Subscription", INFO, "Your subscription will not renew",
                        "The subscription for " + shop + " has been cancelled. Everything keeps working until the end of the current billing period."
                                + " Changed your mind? You can keep your subscription from the billing page.",
                        "Access until", until, null, rows, "Review billing", null);
            }
            case "CANCELLATION_REVERSED" -> new Notice("Subscription", CHECK, "Your subscription will continue",
                    "Good news: the subscription for " + shop + " will renew as usual.",
                    "Plan", plan, null, rows, "View billing", null);
            case "SUBSCRIPTION_ENDED" -> new Notice("Subscription", CROSS, "Your subscription has ended",
                    "The subscription for " + shop + " has ended. You can subscribe again from your billing page at any time.",
                    "Ended on", date(v.get("effectiveAt")), null, rows, "Subscribe again", null);
            case "INVOICE_AVAILABLE" -> {
                String doc = documentLabel(v.get("documentType"));
                yield new Notice("Billing documents", CHECK, "Your " + doc.toLowerCase(Locale.ROOT) + " is ready",
                        "A new " + doc.toLowerCase(Locale.ROOT) + " for " + shop + " is ready. You can view and download it from your billing page.",
                        doc + " number", v.get("invoiceNumber"), null, rows, "View documents", null);
            }
            case "REFUND_ISSUED" -> new Notice("Refund", BACK, "Your refund is on its way",
                    "We have issued a refund for " + shop + ". It can take a few working days to reach your account.",
                    "Refund amount", amount, v.has("invoiceNumber") ? "For " + v.get("invoiceNumber") : null, rows, "View billing", null);
            case "PRICE_CHANGE_NOTICE" -> {
                String old = money(v.get("oldAmount"));
                if (old != null) {
                    rows.add(new Row("Current price", old));
                }
                String from = date(v.get("effectiveAt"));
                yield new Notice("Price change", INFO, "Your plan price is changing",
                        "The price of " + (plan != null ? "the " + plan + " plan" : "your plan") + " for " + shop + " is changing."
                                + (from != null ? " The new price applies from your first renewal on or after " + from + "." : ""),
                        "New price", money(v.get("newAmount")), from != null ? "From " + from : null, rows, "Review billing", null);
            }
            case "COMPLIMENTARY_STARTED" -> {
                String until = date(v.get("effectiveAt"));
                yield new Notice("Your plan", STAR, "Enjoy your complimentary plan",
                        shopStart + " is now on " + (plan != null ? "the " + plan + " plan" : "a complimentary plan") + ", free of charge"
                                + (until != null ? " until " + until : "") + ".",
                        "Plan", plan, until != null ? "Complimentary until " + until : "Complimentary, no end date set", rows, "View billing", null);
            }
            case "COMPLIMENTARY_ENDING" -> new Notice("Your plan", INFO, "Your complimentary plan ends soon",
                    "The complimentary plan for " + shop + " ends soon. Add a payment card so your store keeps running.",
                    "Ends on", date(v.get("effectiveAt")), null, rows, "Review billing", null);
            case "COMPLIMENTARY_ENDED" -> new Notice("Your plan", INFO, "Your complimentary plan has ended",
                    "The complimentary " + (plan != null ? plan + " " : "") + "plan for " + shop + " has ended. Open your billing page to keep your store running.",
                    "Plan", plan, null, rows, "Open billing", null);
            case "CARD_EXPIRING" -> new Notice("Payment card", ALERT, "Your payment card expires soon",
                    "The " + (card != null ? card : "card") + " that pays for " + shop + " expires soon. Add a new card to avoid a missed payment.",
                    "Card expires", v.get("cardExpiry"), card != null ? capital(card) : null, rows, "Update card", null);
            case "CARD_UPDATED" -> new Notice("Payment card", CHECK, "Your payment card was updated",
                    "Future payments for " + shop + " will use your new card.",
                    "Card on file", card != null ? capital(card) : null, null, rows, "Review billing",
                    "Didn’t make this change? Sign in and review your billing settings right away.");
            case "FIRST_PAYMENT_REQUIRED" -> {
                boolean reopen = "PLAN_CHANGED_TO_PAID".equals(v.get("reason"));
                if (plan != null) {
                    rows.add(new Row("Plan", plan));
                }
                if (card != null) {
                    rows.add(new Row("Card on file", capital(card)));
                }
                yield new Notice("Action needed", ALERT, reopen ? "Complete your payment to reopen your store" : "Complete your payment to open your store",
                        BillingMailService.explanation(kind, variables),
                        "Amount due", amount, null, rows, "Complete payment", null);
            }
            case "TRIAL_NOT_GRANTED" -> new Notice("Subscription", CHECK, "Your subscription has started",
                    "The subscription for " + shop + " has started.", "Plan", plan, null, rows, "View billing", null);
            default -> new Notice("Subscription", INFO, "There is an update to your subscription",
                    "There is an update about the subscription for " + shop + ". Open your billing page for the details.",
                    null, null, null, rows, "Open billing", null);
        };
    }

    // ---------------------------------------------------------------------------------------------- formatting

    static String money(String amount) {
        return amount == null ? null : "GHS " + amount;
    }

    /** An ISO instant (or date) as "9 December 2026" in UTC; an unreadable value is shown as it is. */
    static String date(String iso) {
        if (iso == null) {
            return null;
        }
        try {
            return DAY.format(Instant.parse(iso).atZone(ZoneOffset.UTC));
        } catch (DateTimeParseException e) {
            try {
                return DAY.format(OffsetDateTime.parse(iso));
            } catch (DateTimeParseException e2) {
                try {
                    return DAY.format(LocalDate.parse(iso.length() >= 10 ? iso.substring(0, 10) : iso));
                } catch (DateTimeParseException e3) {
                    return iso;
                }
            }
        }
    }

    /** "Visa card ending in 4081", "card ending in 4081", or null without the last four digits. */
    static String card(String brand, String last4) {
        if (last4 == null) {
            return null;
        }
        String b = brand == null ? "" : brand.strip();
        return (b.isEmpty() ? "" : capital(b.toLowerCase(Locale.ROOT)) + " ") + "card ending in " + last4;
    }

    private static String interval(String interval, boolean adjective) {
        if (interval == null) {
            return "";
        }
        return switch (interval) {
            case "MONTHLY" -> adjective ? ", billed monthly" : " per month";
            case "ANNUAL" -> adjective ? ", billed yearly" : " per year";
            default -> "";
        };
    }

    private static String documentLabel(String type) {
        return switch (type == null ? "" : type) {
            case "RECEIPT" -> "Receipt";
            case "CREDIT_NOTE" -> "Credit note";
            default -> "Invoice";
        };
    }

    private static String capital(String s) {
        return s == null || s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** The payload: a blank value or the text "null" (String.valueOf of a missing instant) counts as absent. */
    private record V(Map<String, String> m) {
        String get(String key) {
            String s = m == null ? null : m.get(key);
            return s == null || s.isBlank() || s.equals("null") ? null : s.strip();
        }

        boolean has(String key) {
            return get(key) != null;
        }
    }
}
