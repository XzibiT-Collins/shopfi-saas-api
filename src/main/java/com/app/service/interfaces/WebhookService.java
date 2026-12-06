package com.app.service.interfaces;

import org.springframework.http.ResponseEntity;

public interface WebhookService {
    ResponseEntity<String> checkWebhookSignature(String body, String signature);
}
