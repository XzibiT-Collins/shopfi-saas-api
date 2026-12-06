package com.app.service.interfaces;

import com.app.dto.payment.request.PaymentSettingsRequest;
import com.app.dto.payment.response.PaymentSettingsResponse;

public interface PaymentSettingsService {

    PaymentSettingsResponse save(PaymentSettingsRequest request);

    PaymentSettingsResponse get();

    /** Mints a fresh webhook token; the previous webhook URL stops working immediately. */
    PaymentSettingsResponse rotateWebhookToken();
}
