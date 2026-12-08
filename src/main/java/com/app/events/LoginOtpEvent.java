package com.app.events;

/** A store's login OTP. BRAND-02: {@code tenantSlug} as in {@link UserRegistrationEvent}. */
public record LoginOtpEvent(
        String email,
        String otp,
        String tenantSlug
) {

    /** The OTP is a credential: never print it. */
    @Override
    public String toString() {
        return "LoginOtpEvent[email=" + email + ", otp=<redacted>, tenantSlug=" + tenantSlug + "]";
    }
}
