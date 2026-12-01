package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.console.AdminActions.Action;
import com.example.perfume_budget.platform.billing.ops.BillingOpsService;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Parses and validates the bodies of the console writes (billing.md 7.9, 7.10, 7.11, 11.10): exactly the fields of the schema shape of
 * the action, every violation in ONE field map ({@code 400 Validation failed}). Nothing here reads state: the checks that need it
 * (versions, legality, existence) come after, in the services (check order 17.1). A request never echoes a value in an error.
 */
public final class AdminRequests {

    static final Duration MAX_TERM = Duration.ofDays(5 * 365 + 2);
    static final Duration MAX_TRIAL_EXTENSION = Duration.ofDays(365);

    private AdminRequests() {
    }

    public record ActionRequest(Action action, String reason, int expectedVersion, Instant until, Instant trialEndsAt, Long planId,
                                BillingInterval interval, boolean charge, boolean allowInactive) {
        /** Actions that move money (billing.md 7.11) need an {@code Idempotency-Key}. */
        public boolean needsIdempotencyKey() {
            return action == Action.RETRY_PAYMENT_NOW || (action == Action.CHANGE_PLAN && charge);
        }
    }

    public record GrantRequest(long planId, Instant until, String reason, boolean allowInactive, int expectedVersion) {
    }

    public record EndRequest(String reason, int expectedVersion) {
    }

    public record RefundRequest(long amountPesewas, String reason, boolean cancelSubscription, Long confirmAmountPesewas) {
    }

    public record ReasonRequest(String reason) {
    }

    private static final Map<Action, Set<String>> FIELDS = Map.of(
            Action.ACTIVATE, Set.of("action", "reason", "expectedVersion", "until"),
            Action.RESTRICT, Set.of("action", "reason", "expectedVersion"),
            Action.RESTORE, Set.of("action", "reason", "expectedVersion"),
            Action.EXTEND_TRIAL, Set.of("action", "reason", "expectedVersion", "trialEndsAt"),
            Action.CHANGE_PLAN, Set.of("action", "reason", "expectedVersion", "planId", "interval", "charge", "allowInactive"),
            Action.CANCEL_NOW, Set.of("action", "reason", "expectedVersion"),
            Action.CANCEL_AT_PERIOD_END, Set.of("action", "reason", "expectedVersion"),
            Action.REACTIVATE, Set.of("action", "reason", "expectedVersion"),
            Action.RETRY_PAYMENT_NOW, Set.of("action", "reason", "expectedVersion"),
            Action.CLEAR_PENDING_CHANGE, Set.of("action", "reason", "expectedVersion"));

    public static ActionRequest action(JsonNode b, Instant now) {
        Map<String, String> errors = new LinkedHashMap<>();
        Action action = null;
        JsonNode a = b.get("action");
        if (a == null || a.isNull()) {
            errors.put("action", "is required");
        } else if (!a.isTextual() || !isActionsEndpoint(a.textValue())) {
            errors.put("action", "must be one of " + String.join(", ", Arrays.stream(Action.values()).filter(Action::viaActionsEndpoint).map(Enum::name).toList()));
        } else {
            action = Action.valueOf(a.textValue());
        }
        if (action != null) {
            Set<String> allowed = FIELDS.get(action);
            b.fieldNames().forEachRemaining(f -> {
                if (!allowed.contains(f)) {
                    errors.put(f, "unknown field for this action");
                }
            });
        }
        String reason = reason(b, errors);
        Integer version = version(b, errors);
        Instant until = null;
        Instant trial = null;
        Long planId = null;
        BillingInterval interval = null;
        boolean charge = false;
        boolean inactive = false;
        if (action == Action.ACTIVATE && b.has("until") && !b.get("until").isNull()) {
            until = future(b, "until", now, MAX_TERM, errors);
        }
        if (action == Action.EXTEND_TRIAL) {
            if (!b.has("trialEndsAt") || b.get("trialEndsAt").isNull()) {
                errors.put("trialEndsAt", "is required");
            } else {
                trial = future(b, "trialEndsAt", now, MAX_TRIAL_EXTENSION, errors);
            }
        }
        if (action == Action.CHANGE_PLAN) {
            JsonNode p = b.get("planId");
            if (p == null || p.isNull()) {
                errors.put("planId", "is required");
            } else if (!p.isIntegralNumber() || !p.canConvertToLong() || p.asLong() < 1) {
                errors.put("planId", "must be a positive whole number");
            } else {
                planId = p.asLong();
            }
            if (b.has("interval") && !b.get("interval").isNull()) {
                JsonNode i = b.get("interval");
                if (i.isTextual() && (i.textValue().equals("MONTHLY") || i.textValue().equals("ANNUAL"))) {
                    interval = BillingInterval.valueOf(i.textValue());
                } else {
                    errors.put("interval", "must be MONTHLY or ANNUAL");
                }
            }
            charge = bool(b, "charge", errors);
            inactive = bool(b, "allowInactive", errors);
        }
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
        return new ActionRequest(action, reason, version, until, trial, planId, interval, charge, inactive);
    }

    private static boolean isActionsEndpoint(String s) {
        try {
            return Action.valueOf(s).viaActionsEndpoint();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static GrantRequest grant(JsonNode b, Instant now) {
        Map<String, String> errors = new LinkedHashMap<>();
        unknown(b, Set.of("planId", "until", "reason", "allowInactive", "expectedVersion"), errors);
        Long planId = null;
        JsonNode p = b.get("planId");
        if (p == null || p.isNull()) {
            errors.put("planId", "is required");
        } else if (!p.isIntegralNumber() || !p.canConvertToLong() || p.asLong() < 1) {
            errors.put("planId", "must be a positive whole number");
        } else {
            planId = p.asLong();
        }
        Instant until = null;
        if (!b.has("until")) {
            errors.put("until", "is required (null for an open-ended grant)");
        } else if (!b.get("until").isNull()) {
            until = future(b, "until", now, MAX_TERM, errors);
        }
        String reason = reason(b, errors);
        boolean inactive = bool(b, "allowInactive", errors);
        Integer version = version(b, errors);
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
        return new GrantRequest(planId, until, reason, inactive, version);
    }

    public static EndRequest end(JsonNode b) {
        Map<String, String> errors = new LinkedHashMap<>();
        unknown(b, Set.of("reason", "expectedVersion"), errors);
        String reason = reason(b, errors);
        Integer version = version(b, errors);
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
        return new EndRequest(reason, version);
    }

    /** The refund body; the second confirmation of a large refund needs the threshold of the settings, applied by the caller. */
    public static RefundRequest refund(JsonNode b) {
        Map<String, String> errors = new LinkedHashMap<>();
        unknown(b, Set.of("amountPesewas", "reason", "cancelSubscription", "confirmAmountPesewas"), errors);
        Long amount = null;
        JsonNode a = b.get("amountPesewas");
        if (a == null || a.isNull()) {
            errors.put("amountPesewas", "is required");
        } else if (!a.isIntegralNumber() || !a.canConvertToLong() || a.asLong() < 1) {
            errors.put("amountPesewas", "must be a whole number of pesewas, at least 1");
        } else {
            amount = a.asLong();
        }
        String reason = reason(b, errors);
        boolean cancel = bool(b, "cancelSubscription", errors);
        Long confirm = null;
        JsonNode c = b.get("confirmAmountPesewas");
        if (c != null && !c.isNull()) {
            if (!c.isIntegralNumber() || !c.canConvertToLong() || c.asLong() < 1) {
                errors.put("confirmAmountPesewas", "must be a whole number of pesewas, at least 1");
            } else {
                confirm = c.asLong();
            }
        }
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
        return new RefundRequest(amount, reason, cancel, confirm);
    }

    public static ReasonRequest reasonOnly(JsonNode b) {
        Map<String, String> errors = new LinkedHashMap<>();
        unknown(b, Set.of("reason"), errors);
        String reason = reason(b, errors);
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
        return new ReasonRequest(reason);
    }

    // ------------------------------------------------------------------------------------------------------------ fields

    private static void unknown(JsonNode b, Set<String> allowed, Map<String, String> errors) {
        b.fieldNames().forEachRemaining(f -> {
            if (!allowed.contains(f)) {
                errors.put(f, "unknown field");
            }
        });
    }

    private static String reason(JsonNode b, Map<String, String> errors) {
        JsonNode r = b.get("reason");
        if (r == null || r.isNull()) {
            errors.put("reason", "is required");
            return null;
        }
        try {
            return BillingOpsService.requireReason(r.isTextual() ? r.textValue() : null);
        } catch (PlanValidationException e) {
            errors.put("reason", "must be 5 to 500 characters of plain text");
            return null;
        }
    }

    private static Integer version(JsonNode b, Map<String, String> errors) {
        JsonNode v = b.get("expectedVersion");
        if (v == null || v.isNull()) {
            errors.put("expectedVersion", "is required");
            return null;
        }
        if (!v.isIntegralNumber() || !v.canConvertToInt() || v.asInt() < 0) {
            errors.put("expectedVersion", "must be a whole number, 0 or more");
            return null;
        }
        return v.asInt();
    }

    private static boolean bool(JsonNode b, String field, Map<String, String> errors) {
        JsonNode v = b.get(field);
        if (v == null || v.isNull()) {
            return false;
        }
        if (!v.isBoolean()) {
            errors.put(field, "must be true or false");
            return false;
        }
        return v.booleanValue();
    }

    private static Instant future(JsonNode b, String field, Instant now, Duration max, Map<String, String> errors) {
        JsonNode v = b.get(field);
        if (!v.isTextual() || !v.textValue().endsWith("Z")) {
            errors.put(field, "must be a UTC timestamp ending in Z");
            return null;
        }
        try {
            Instant t = Instant.parse(v.textValue());
            if (!t.isAfter(now)) {
                errors.put(field, "must be in the future");
                return null;
            }
            if (t.isAfter(now.plus(max))) {
                errors.put(field, "is too far in the future");
                return null;
            }
            return t;
        } catch (DateTimeParseException e) {
            errors.put(field, "must be a UTC timestamp ending in Z");
            return null;
        }
    }
}
