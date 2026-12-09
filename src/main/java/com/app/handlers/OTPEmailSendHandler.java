package com.app.handlers;

import com.app.entitlement.NotPlanGated;
import com.app.events.LoginOtpEvent;
import com.app.events.OwnerSignupOtpEvent;
import com.app.events.UserRegistrationEvent;
import com.app.notification.EmailService;
import com.app.notification.OtpPurpose;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * EVT-01: OTP e-mails go out only for work that committed (a signup / resend whose transaction rolls back must not
 * mail a code that was never stored), once per committed transaction; published outside a transaction (the usual
 * case: the code lives in Redis) they are sent at once. Sent on the dedicated mail executor.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OTPEmailSendHandler {
    private final EmailService emailService;
    private final MailDispatcher mailDispatcher;

    @NotPlanGated(reason = "auth mail, never plan-gated")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleUserRegistrationOtpEvent(UserRegistrationEvent event){
        mailDispatcher.submit("registration OTP e-mail", MailDispatcher.reference(event), () -> {
            log.info("Registration OTP e-mail requested"); // never the address (F3)
            emailService.sendOtpEmail(event.email(), event.otp(), event.tenantSlug(), OtpPurpose.VERIFY_EMAIL);
        });
    }

    @NotPlanGated(reason = "auth mail, never plan-gated (login reads the OTP flag only, plans.md 15)")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleLoginOtpEvent(LoginOtpEvent event) {
        mailDispatcher.submit("login OTP e-mail", MailDispatcher.reference(event), () -> {
            log.info("Login OTP e-mail requested"); // never the address (F3)
            emailService.sendOtpEmail(event.email(), event.otp(), event.tenantSlug(), OtpPurpose.SIGN_IN);
        });
    }

    /** BRAND-02: the onboarding code of a new store owner, a platform e-mail (APP_NAME). */
    @NotPlanGated(reason = "platform onboarding mail, no tenant plan applies")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleOwnerSignupOtpEvent(OwnerSignupOtpEvent event) {
        mailDispatcher.submit("signup OTP e-mail", MailDispatcher.reference(event), () -> {
            log.info("Signup OTP e-mail requested"); // never the address (F3)
            emailService.sendOwnerSignupOtpEmail(event.email(), event.otp());
        });
    }
}
