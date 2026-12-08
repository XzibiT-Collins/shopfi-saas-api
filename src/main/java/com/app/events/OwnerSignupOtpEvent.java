package com.app.events;

/**
 * BRAND-02: the code e-mailed to a new store OWNER during platform onboarding. It is a platform e-mail (the store does
 * not exist yet), so it is branded with APP_NAME, unlike a store's own {@link UserRegistrationEvent}.
 */
public record OwnerSignupOtpEvent(
        String email,
        String otp
) {

    /** The OTP is a credential: never print it. */
    @Override
    public String toString() {
        return "OwnerSignupOtpEvent[email=" + email + ", otp=<redacted>]";
    }
}
