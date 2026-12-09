package com.app.notification;

/**
 * EMAIL-01: why a store's one-time code was mailed, so each e-mail says what the code is for (its own subject, headline
 * and wording). The platform owner's signup code has its own method ({@link EmailService#sendOwnerSignupOtpEmail}).
 */
public enum OtpPurpose {
    /** A new customer account: the code proves the e-mail address (registration and its resend). */
    VERIFY_EMAIL,
    /** A sign-in that needs a code as its second step (login and its resend). */
    SIGN_IN
}
