package com.app.service;

import com.app.dto.payment.request.PaymentSettingsRequest;
import com.app.exception.BadRequestException;
import com.app.model.PaymentGatewayConfig;
import com.app.platform.repository.TenantRepository;
import com.app.repository.PaymentGatewayConfigRepository;
import com.app.utils.AesGcmEncryptor;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

/** TENANT-09: blank secret keeps the stored one; first-time save without a secret is rejected. */
class PaymentSettingsBlankSecretTest {

    private final PaymentGatewayConfigRepository repo = mock(PaymentGatewayConfigRepository.class);
    private final AesGcmEncryptor encryptor = mock(AesGcmEncryptor.class);
    private final PaymentSettingsServiceImpl service =
            new PaymentSettingsServiceImpl(repo, mock(TenantRepository.class), encryptor, new PassThroughLockTimeout());

    @Test
    void firstTimeSaveWithBlankSecretIsRejected() {
        when(repo.findTopByOrderByIdAsc()).thenReturn(Optional.empty());
        assertThrows(BadRequestException.class,
                () -> service.save(new PaymentSettingsRequest("  ", "pk_test", true)));
        assertThrows(BadRequestException.class,
                () -> service.save(new PaymentSettingsRequest(null, "pk_test", true)));
        verify(repo, never()).save(any());
    }

    @Test
    void firstTimeSaveWhereStoredSecretIsBlankIsRejected() {
        PaymentGatewayConfig existing = new PaymentGatewayConfig();
        existing.setSecretKeyEncrypted("");
        when(repo.findTopByOrderByIdAsc()).thenReturn(Optional.of(existing));
        assertThrows(BadRequestException.class,
                () -> service.save(new PaymentSettingsRequest("", "pk_test", true)));
    }
}
