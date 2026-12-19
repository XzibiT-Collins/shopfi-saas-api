package com.app.service;

import com.app.dto.auth.request.LoginRequest;
import com.app.dto.auth.request.LoginOtpResendRequest;
import com.app.dto.auth.request.LoginOtpVerificationRequest;
import com.app.dto.auth.request.OtpVerificationRequest;
import com.app.dto.auth.request.RegistrationRequest;
import com.app.dto.auth.request.ResetPasswordRequest;
import com.app.dto.auth.response.AuthResponse;
import com.app.dto.auth.response.LoginResponse;
import com.app.enums.FeatureFlagKey;
import com.app.enums.FrontDeskPermission;
import com.app.enums.UserRole;
import com.app.exception.BadRequestException;
import com.app.exception.DuplicateResourceException;
import com.app.exception.InactiveAccountException;
import com.app.model.User;
import com.app.repository.UserRepository;
import com.app.exception.RateLimitExceededException;
import com.app.security.StoreDeviceTokens;
import com.app.security.StoreLoginProperties;
import com.app.security.StoreLoginRateLimiter;
import com.app.service.interfaces.FrontDeskAccessService;
import com.app.service.interfaces.FeatureFlagService;
import com.app.service.interfaces.OtpService;
import com.app.utils.AuthCookieUtil;
import com.app.utils.AuthUserUtil;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthServiceImplTest {

    @Mock
    private UserRepository userRepository;
    @Spy
    private StoreLoginRateLimiter loginRateLimiter = new StoreLoginRateLimiter(new StoreLoginProperties());
    @Spy
    private StoreDeviceTokens deviceTokens = new StoreDeviceTokens(
            java.util.Base64.getEncoder().encodeToString(new byte[32]), new StoreLoginProperties(), true, "None");
    @Mock
    private AuthCookieUtil authCookieUtil;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private AuthUserUtil authUserUtil;
    @Mock
    private OtpService otpService;
    @Mock
    private FeatureFlagService featureFlagService;
    @Mock
    private FrontDeskAccessService frontDeskAccessService;

    @InjectMocks
    private AuthServiceImpl authService;

    @Mock
    private HttpServletRequest request;
    @Mock
    private HttpServletResponse response;

    private User testUser;
    private LoginRequest loginRequest;
    private RegistrationRequest registrationRequest;
    private OtpVerificationRequest otpRequest;
    private LoginOtpVerificationRequest loginOtpVerificationRequest;
    private LoginOtpResendRequest loginOtpResendRequest;

    @BeforeEach
    void setUp() {
        testUser = User.builder()
                .id(1L)
                .email("test@example.com")
                .fullName("Test User")
                .password("encodedPassword")
                .isActive(true)
                .emailVerified(true)
                .roles(UserRole.CUSTOMER)
                .build();

        loginRequest = new LoginRequest("test@example.com", "password");
        registrationRequest = new RegistrationRequest("test@example.com", "Test User", "password", "password");
        otpRequest = new OtpVerificationRequest("test@example.com", "123456");
        loginOtpVerificationRequest = new LoginOtpVerificationRequest("challenge-123", "123456");
        loginOtpResendRequest = new LoginOtpResendRequest("challenge-123");
    }

    @org.junit.jupiter.api.AfterEach
    void clearTenant() {
        com.app.tenancy.TenantContext.clear();
    }

    @Test
    void login_Success() {
        com.app.tenancy.TenantContext.set(com.app.tenancy.TenantIdentity.tenant("acme", "tenant_acme"));
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.of(testUser));
        when(passwordEncoder.matches("password", "encodedPassword")).thenReturn(true);
        when(featureFlagService.isEnabled(FeatureFlagKey.LOGIN_OTP, testUser.getRoles())).thenReturn(false);
        when(frontDeskAccessService.getEffectivePermissions(testUser)).thenReturn(Set.of());

        LoginResponse result = authService.login(loginRequest, request, response);

        assertNotNull(result);
        assertFalse(result.requiresOtp());
        assertNotNull(result.auth());
        assertEquals(testUser.getEmail(), result.auth().email());
        assertEquals(testUser.getFullName(), result.auth().fullName());
        verify(authCookieUtil).setAuthCookies(null, response, testUser);
        verify(response).addHeader(eq("Set-Cookie"), startsWith(StoreDeviceTokens.COOKIE_PREFIX));
    }

    @Test
    void login_Success_WhenLoginOtpEnabled_ReturnsChallenge() {
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.of(testUser));
        when(passwordEncoder.matches("password", "encodedPassword")).thenReturn(true);
        when(featureFlagService.isEnabled(FeatureFlagKey.LOGIN_OTP, testUser.getRoles())).thenReturn(true);
        when(otpService.initiateLoginOtp(testUser.getEmail())).thenReturn("challenge-123");

        LoginResponse result = authService.login(loginRequest, request, response);

        assertTrue(result.requiresOtp());
        assertEquals("challenge-123", result.challengeToken());
        assertEquals(testUser.getEmail(), result.email());
        assertNull(result.auth());
        verify(authCookieUtil, never()).setAuthCookies(any(), any(), any());
        verify(response, never()).addHeader(any(), any()); // the device cookie waits for the code
    }

    @Test
    void login_Failure_InvalidCredentials() {
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.of(testUser));
        when(passwordEncoder.matches("password", "encodedPassword")).thenReturn(false);

        BadCredentialsException e = assertThrows(BadCredentialsException.class,
                () -> authService.login(loginRequest, request, response));
        assertEquals("Bad credentials", e.getMessage());
    }

    @Test
    void login_UnknownEmail_ComparesADummyHash_andAnswersLikeAWrongPassword() {
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.empty());
        when(passwordEncoder.encode(anyString())).thenReturn("dummyHash");
        when(passwordEncoder.matches("password", "dummyHash")).thenReturn(true); // even a "match" never signs in

        BadCredentialsException e = assertThrows(BadCredentialsException.class,
                () -> authService.login(loginRequest, request, response));
        assertEquals("Bad credentials", e.getMessage());
        verify(passwordEncoder).matches("password", "dummyHash");
    }

    @Test
    void login_InactiveUser_AnswersLikeAWrongPassword_afterTheCompare() {
        testUser.setActive(false);
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.of(testUser));
        when(passwordEncoder.matches("password", "encodedPassword")).thenReturn(true);

        BadCredentialsException e = assertThrows(BadCredentialsException.class,
                () -> authService.login(loginRequest, request, response));
        assertEquals("Bad credentials", e.getMessage());
        verify(passwordEncoder).matches("password", "encodedPassword");
    }

    @Test
    void login_Failure_UnverifiedUser() {
        testUser.setEmailVerified(false);
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.of(testUser));
        when(passwordEncoder.matches("password", "encodedPassword")).thenReturn(true);

        InactiveAccountException e = assertThrows(InactiveAccountException.class,
                () -> authService.login(loginRequest, request, response));
        assertEquals("Email address has not been verified.", e.getMessage());
    }

    @Test
    void login_PasswordOver72Bytes_neverMatches() {
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.of(testUser));
        when(passwordEncoder.matches("", "encodedPassword")).thenReturn(false);

        assertThrows(BadCredentialsException.class,
                () -> authService.login(new LoginRequest("test@example.com", "A1!" + "x".repeat(80)), request, response));
        verify(passwordEncoder, never()).matches(startsWith("A1!"), anyString());
    }

    @Test
    void login_FailuresAreThrottled_andTheRightPasswordIsRefunded() {
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.of(testUser));
        when(passwordEncoder.matches("password", "encodedPassword")).thenReturn(true);
        when(passwordEncoder.matches("wrong", "encodedPassword")).thenReturn(false);
        when(featureFlagService.isEnabled(FeatureFlagKey.LOGIN_OTP, testUser.getRoles())).thenReturn(false);
        LoginRequest wrong = new LoginRequest("test@example.com", "wrong");
        // many right passwords cost the account nothing
        for (int i = 0; i < 8; i++) {
            authService.login(loginRequest, request, response);
        }
        for (int i = 0; i < 5; i++) {
            assertThrows(BadCredentialsException.class, () -> authService.login(wrong, request, response));
        }
        assertThrows(RateLimitExceededException.class, () -> authService.login(wrong, request, response));
        assertThrows(RateLimitExceededException.class, () -> authService.login(loginRequest, request, response));
    }

    @Test
    void register_Success() {
        when(userRepository.existsByEmail(anyString())).thenReturn(false);
        when(passwordEncoder.encode(anyString())).thenReturn("encodedPassword");
        when(userRepository.save(any(User.class))).thenReturn(testUser);

        authService.register(registrationRequest);

        verify(userRepository).save(any(User.class));
        verify(otpService).sendRegistrationOtp(anyString());
    }

    @Test
    void register_Failure_PasswordsDoNotMatch() {
        RegistrationRequest invalidRequest = new RegistrationRequest("test@example.com", "Test User", "password", "wrongPassword");

        assertThrows(BadRequestException.class, () -> authService.register(invalidRequest));
    }

    @Test
    void register_Failure_EmailAlreadyExists() {
        when(userRepository.existsByEmail(anyString())).thenReturn(true);

        assertThrows(DuplicateResourceException.class, () -> authService.register(registrationRequest));
    }

    @Test
    void verifyRegistrationOtp_Success() {
        when(otpService.verifyRegistrationOtp(anyString(), anyString())).thenReturn(true);
        when(userRepository.findByEmail(anyString())).thenReturn(Optional.of(testUser));
        when(userRepository.save(any(User.class))).thenReturn(testUser);
        when(frontDeskAccessService.getEffectivePermissions(testUser)).thenReturn(Set.of());

        AuthResponse result = authService.verifyRegistrationOtp(otpRequest, response, request);

        assertNotNull(result);
        assertTrue(testUser.isEmailVerified());
        assertTrue(testUser.isActive());
        verify(authCookieUtil).setAuthCookies(request, response, testUser);
    }

    @Test
    void verifyRegistrationOtp_Failure_InvalidOtp() {
        when(otpService.verifyRegistrationOtp(anyString(), anyString())).thenReturn(false);

        assertThrows(BadRequestException.class, () -> authService.verifyRegistrationOtp(otpRequest, response, request));
    }

    @Test
    void verifyRegistrationOtp_Failure_UserNotFound() {
        when(otpService.verifyRegistrationOtp(anyString(), anyString())).thenReturn(true);
        when(userRepository.findByEmail(anyString())).thenReturn(Optional.empty());

        assertThrows(BadCredentialsException.class, () -> authService.verifyRegistrationOtp(otpRequest, response, request));
    }

    @Test
    void verifyLoginOtp_Success() {
        when(otpService.getEmailFromLoginChallenge("challenge-123")).thenReturn(testUser.getEmail());
        when(otpService.verifyLoginOtp("challenge-123", "123456")).thenReturn(true);
        when(userRepository.findByEmail(testUser.getEmail())).thenReturn(Optional.of(testUser));
        when(frontDeskAccessService.getEffectivePermissions(testUser)).thenReturn(Set.of());

        AuthResponse result = authService.verifyLoginOtp(loginOtpVerificationRequest, request, response);

        assertNotNull(result);
        assertEquals(testUser.getEmail(), result.email());
        verify(authCookieUtil).setAuthCookies(null, response, testUser);
    }

    @Test
    void verifyLoginOtp_Failure_InvalidChallenge() {
        when(otpService.getEmailFromLoginChallenge("challenge-123")).thenReturn(null);

        assertThrows(BadRequestException.class, () -> authService.verifyLoginOtp(loginOtpVerificationRequest, request, response));
    }

    @Test
    void verifyLoginOtp_Failure_InvalidOtp() {
        when(otpService.getEmailFromLoginChallenge("challenge-123")).thenReturn(testUser.getEmail());
        when(otpService.verifyLoginOtp("challenge-123", "123456")).thenReturn(false);

        assertThrows(BadRequestException.class, () -> authService.verifyLoginOtp(loginOtpVerificationRequest, request, response));
    }

    @Test
    void resendRegistrationOtp_Success() {
        testUser.setEmailVerified(false);
        when(userRepository.findByEmail(anyString())).thenReturn(Optional.of(testUser));

        authService.resendRegistrationOtp("test@example.com");

        verify(otpService).sendRegistrationOtp(testUser.getEmail());
        verify(otpService, never()).issueDecoyRegistrationOtp(anyString());
    }

    @Test
    void resendRegistrationOtp_UnknownEmail_succeedsSilently_noEnumeration() {
        // AUTH-01 AC3: was BadCredentialsException("User not found"), which revealed that the account does not exist.
        when(userRepository.findByEmail(anyString())).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> authService.resendRegistrationOtp("Test@Example.com "));

        verify(otpService, never()).sendRegistrationOtp(anyString());
        verify(otpService).issueDecoyRegistrationOtp("test@example.com");
    }

    @Test
    void resendRegistrationOtp_AlreadyVerifiedEmail_isIndistinguishableAndSendsNothing() {
        testUser.setEmailVerified(true);
        when(userRepository.findByEmail(anyString())).thenReturn(Optional.of(testUser));

        assertDoesNotThrow(() -> authService.resendRegistrationOtp("test@example.com"));

        verify(otpService, never()).sendRegistrationOtp(anyString());
        verify(otpService).issueDecoyRegistrationOtp("test@example.com");
    }

    @Test
    void resendLoginOtp_Success() {
        authService.resendLoginOtp(loginOtpResendRequest);

        verify(otpService).resendLoginOtp("challenge-123");
    }

    @Test
    void loggedInUser_Success() {
        when(authUserUtil.getCurrentUser()).thenReturn(testUser);
        when(frontDeskAccessService.getEffectivePermissions(testUser)).thenReturn(Set.of());

        AuthResponse result = authService.loggedInUser();

        assertNotNull(result);
        assertEquals(testUser.getEmail(), result.email());
        assertTrue(result.permissions().isEmpty());
    }

    @Test
    void loggedInUser_FrontDeskIncludesEffectivePermissions() {
        testUser.setRoles(UserRole.FRONT_DESK);
        when(authUserUtil.getCurrentUser()).thenReturn(testUser);
        when(frontDeskAccessService.getEffectivePermissions(testUser))
                .thenReturn(Set.of(FrontDeskPermission.WALK_IN_ORDER_CREATE, FrontDeskPermission.CUSTOMER_SEARCH));

        AuthResponse result = authService.loggedInUser();

        assertEquals(UserRole.FRONT_DESK, result.role());
        assertEquals(Set.of(FrontDeskPermission.WALK_IN_ORDER_CREATE, FrontDeskPermission.CUSTOMER_SEARCH), result.permissions());
    }

    @Test
    void logout_Success() {
        authService.logout(response);
        verify(authCookieUtil).removeAuthCookies(response);
    }

    @Test
    void forgotPassword_Success() {
        when(userRepository.findByEmail(anyString())).thenReturn(Optional.of(testUser));

        authService.forgotPassword("test@example.com");

        verify(otpService).requestResetPasswordToken(testUser.getEmail(), testUser.getFullName());
    }

    @Test
    void forgotPassword_UserNotFound() {
        when(userRepository.findByEmail(anyString())).thenReturn(Optional.empty());

        authService.forgotPassword("test@example.com");

        verify(otpService, never()).requestResetPasswordToken(anyString(), anyString());
    }

    @Test
    void resetPassword_Success() {
        String token = "valid-token";
        ResetPasswordRequest resetRequest = new ResetPasswordRequest("newPassword", "newPassword");
        when(otpService.verifyResetPasswordToken(token)).thenReturn(true);
        when(otpService.getEmailFromResetPasswordToken(token)).thenReturn("test@example.com");
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.of(testUser));
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(false);
        when(passwordEncoder.encode(anyString())).thenReturn("newEncodedPassword");

        authService.resetPassword(resetRequest, token);

        verify(userRepository).save(testUser);
        verify(otpService).invalidateResetPasswordToken(token);
    }

    @Test
    void resetPassword_Failure_InvalidToken() {
        when(otpService.verifyResetPasswordToken(anyString())).thenReturn(false);

        assertThrows(IllegalArgumentException.class, () -> authService.resetPassword(new ResetPasswordRequest("p", "p"), "invalid"));
    }

    @Test
    void resetPassword_Failure_PasswordsDoNotMatch() {
        when(otpService.verifyResetPasswordToken(anyString())).thenReturn(true);
        ResetPasswordRequest resetRequest = new ResetPasswordRequest("pass1", "pass2");

        assertThrows(BadRequestException.class, () -> authService.resetPassword(resetRequest, "token"));
    }

    @Test
    void resetPassword_Failure_SameAsOldPassword() {
        String token = "valid-token";
        ResetPasswordRequest resetRequest = new ResetPasswordRequest("oldPassword", "oldPassword");
        when(otpService.verifyResetPasswordToken(token)).thenReturn(true);
        when(otpService.getEmailFromResetPasswordToken(token)).thenReturn("test@example.com");
        when(userRepository.findByEmail("test@example.com")).thenReturn(Optional.of(testUser));
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(true);

        assertThrows(BadRequestException.class, () -> authService.resetPassword(resetRequest, token));
    }

    @Test
    void refreshAccessToken_Success() {
        authService.refreshAccessToken("refreshToken", response);
        verify(authCookieUtil).refreshAccessToken("refreshToken", response);
    }
}
