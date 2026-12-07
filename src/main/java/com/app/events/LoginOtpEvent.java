package com.app.events;

public record LoginOtpEvent(
        String email,
        String otp
) {
}
