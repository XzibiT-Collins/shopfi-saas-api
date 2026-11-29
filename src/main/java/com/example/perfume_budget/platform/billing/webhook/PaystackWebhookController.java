package com.example.perfume_budget.platform.billing.webhook;

import com.example.perfume_budget.dto.CustomApiResponse;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.security.ClientIps;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Optional;

/**
 * {@code POST /api/v1/platform/billing/webhooks/paystack/{environment}} (billing.md 12). Public by design (an exact-path
 * {@code permitAll} placed before the platform SUPER_ADMIN rule); authenticated only by the HMAC. The body is read ONCE as
 * raw bytes, capped at 64 KiB WHILE STREAMING (the {@code Content-Length} header is never trusted); it is never bound by
 * Spring (so no converter or logger ever sees it) and never logged. No cookie, no CORS header, no tenant.
 */
@RestController
@RequestMapping("/api/v1/platform/billing/webhooks/paystack")
public class PaystackWebhookController {

    public static final int MAX_BODY_BYTES = 64 * 1024;
    private static final String SIGNATURE_HEADER = "x-paystack-signature";

    private final BillingWebhookReceiver receiver;
    private final WebhookConfigCache config;
    private final io.micrometer.core.instrument.MeterRegistry meters;

    public PaystackWebhookController(BillingWebhookReceiver receiver, WebhookConfigCache config, io.micrometer.core.instrument.MeterRegistry meters) {
        this.meters = meters;
        this.receiver = receiver;
        this.config = config;
    }

    @PostMapping(path = "/{environment}")
    public ResponseEntity<CustomApiResponse<?>> receive(@PathVariable String environment, HttpServletRequest request) throws IOException {
        Optional<BillingEnvironment> env = BillingEnvironment.fromPath(environment);
        if (env.isEmpty()) {
            return text(HttpStatus.NOT_FOUND, "Not found");
        }
        String signature = request.getHeader(SIGNATURE_HEADER);
        if (!WebhookSignature.wellFormed(signature)) {
            // a missing or malformed header is rejected before ANY settings or credentials read or decrypt (flood protection)
            receiver.invalid(env.get());
            return text(HttpStatus.UNAUTHORIZED, "Invalid signature");
        }
        if (!ipAllowed(request)) {
            return text(HttpStatus.NOT_FOUND, "Not found"); // checked before the body is read
        }
        byte[] raw = readCapped(request.getInputStream());
        if (raw == null) {
            return text(HttpStatus.PAYLOAD_TOO_LARGE, "Payload too large");
        }
        BillingWebhookReceiver.Result result = receiver.receive(env.get(), raw, signature);
        return switch (result) {
            case INVALID_SIGNATURE -> text(HttpStatus.UNAUTHORIZED, "Invalid signature");
            case MALFORMED -> text(HttpStatus.BAD_REQUEST, "Invalid payload");
            case UNAVAILABLE -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON)
                    .body(CustomApiResponse.error("Service unavailable"));
            case ACCEPTED -> ack("Accepted");
            case DUPLICATE -> ack("Duplicate");
            case IGNORED -> ack("Ignored");
        };
    }

    private boolean ipAllowed(HttpServletRequest request) {
        try {
            return config.ipAllowed(ClientIps.clientIp(request));
        } catch (RuntimeException e) {
            // an allow-list that cannot be read or checked FAILS CLOSED (404, with a metric): the HMAC is required either way
            meters.counter("shopfi.billing.webhook.allowlist.error").increment();
            return false;
        }
    }

    /** Reads at most {@link #MAX_BODY_BYTES}; null when the stream holds more (the stream is not read further). */
    static byte[] readCapped(InputStream in) throws IOException {
        byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
        return bytes.length > MAX_BODY_BYTES ? null : bytes;
    }

    private static ResponseEntity<CustomApiResponse<?>> ack(String result) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(CustomApiResponse.success(Map.of("result", result)));
    }

    private static ResponseEntity<CustomApiResponse<?>> text(HttpStatus status, String description) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(CustomApiResponse.error(description));
    }
}
