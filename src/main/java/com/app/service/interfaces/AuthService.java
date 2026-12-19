package com.app.service.interfaces;

import com.app.dto.auth.request.ChangePasswordRequest;
import com.app.dto.auth.request.UpdateProfileRequest;
import com.app.dto.auth.request.LoginRequest;
import com.app.dto.auth.request.LoginOtpResendRequest;
import com.app.dto.auth.request.LoginOtpVerificationRequest;
import com.app.dto.auth.request.OtpVerificationRequest;
import com.app.dto.auth.request.RegistrationRequest;
import com.app.dto.auth.request.ResetPasswordRequest;
import com.app.dto.auth.response.AuthResponse;
import com.app.dto.auth.response.LoginResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public interface AuthService {
    /**
     * LOGIN-RL-01: tenant password login, throttled per client IP and (failures only) per tenant + email; {@code httpRequest}
     * supplies the client IP and this store's device cookie (see {@code StoreLoginRateLimiter}).
     */
    LoginResponse login(LoginRequest request, HttpServletRequest httpRequest, HttpServletResponse response);
    void register(RegistrationRequest request);

    AuthResponse verifyRegistrationOtp(OtpVerificationRequest otpRequest, HttpServletResponse response, HttpServletRequest request);
    AuthResponse verifyLoginOtp(LoginOtpVerificationRequest otpRequest, HttpServletRequest httpRequest,
                                HttpServletResponse response);

    void resendRegistrationOtp(String email);
    void resendLoginOtp(LoginOtpResendRequest request);

    AuthResponse loggedInUser();

    /** API-RD-08: {@code PATCH /auth/me}, the caller's own full name. */
    AuthResponse updateProfile(UpdateProfileRequest request);

    /** API-RD-08: {@code POST /auth/change-password}; revokes every older token and re-issues the caller's cookies. */
    void changePassword(ChangePasswordRequest request, HttpServletResponse response);
    void logout(HttpServletResponse response);

    void forgotPassword(String email);

    void resetPassword(ResetPasswordRequest resetPasswordRequest, String resetPasswordToken);

    void refreshAccessToken(String refreshToken, HttpServletResponse response);
}
