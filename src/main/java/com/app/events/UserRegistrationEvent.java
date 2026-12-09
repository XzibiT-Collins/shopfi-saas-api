package com.app.events;

/**
 * A store's registration OTP. BRAND-02: {@code tenantSlug} is the store the account belongs to, captured when the event is
 * published (the e-mail is sent on a mail worker, where the request's tenant may no longer be bound) so the e-mail
 * carries that store's name. A platform signup (a new store owner) publishes {@link OwnerSignupOtpEvent} instead.
 */
public record UserRegistrationEvent(
        String email,
        String otp,
        String tenantSlug
) {

    /** The OTP is a credential: never print it (events can end up in logs, debuggers and exception messages). */
    @Override
    public String toString() {
        return "UserRegistrationEvent[email=" + email + ", otp=<redacted>, tenantSlug=" + tenantSlug + "]";
    }
}
