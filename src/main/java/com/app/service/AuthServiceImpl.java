package com.app.service;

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
import com.app.enums.FeatureFlagKey;
import com.app.exception.BadRequestException;
import com.app.exception.DuplicateResourceException;
import com.app.exception.InactiveAccountException;
import com.app.mapper.UserMapper;
import com.app.model.User;
import com.app.repository.UserRepository;
import com.app.security.ClientIps;
import com.app.security.StoreDeviceTokens;
import com.app.security.StoreLoginRateLimiter;
import com.app.tenancy.TenantContext;
import com.app.service.interfaces.AuthService;
import com.app.service.interfaces.FrontDeskAccessService;
import com.app.service.interfaces.FeatureFlagService;
import com.app.service.interfaces.OtpService;
import com.app.utils.AuthCookieUtil;
import com.app.utils.AuthUserUtil;
import com.app.validation.PasswordPolicy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {
    private final UserRepository userRepository;
    private final AuthCookieUtil authCookieUtil;
    private final PasswordEncoder passwordEncoder;
    private final AuthUserUtil authUserUtil;
    private final OtpService otpService;
    private final FeatureFlagService featureFlagService;
    private final FrontDeskAccessService frontDeskAccessService;
    private final AccountSelfService accountSelfService;
    private final StoreLoginRateLimiter loginRateLimiter;
    private final StoreDeviceTokens deviceTokens;

    /** The answer for a wrong password, an unknown email, another store's account and a deactivated account alike. */
    static final String BAD_CREDENTIALS = "Bad credentials";
    static final String UNVERIFIED = "Email address has not been verified.";
    /** BCrypt reads at most 72 bytes; a longer password never matches (and is never truncated into a match). */
    private static final int MAX_PASSWORD_BYTES = 72;

    /** Hash of a random value, same encoder and cost as real hashes: compared when no usable password hash exists. */
    private volatile String dummyHash;

    private String dummyHash() {
        String h = dummyHash;
        if (h == null) {
            synchronized (this) {
                if (dummyHash == null) {
                    dummyHash = passwordEncoder.encode(java.util.UUID.randomUUID().toString());
                }
                h = dummyHash;
            }
        }
        return h;
    }

    /**
     * LOGIN-RL-01. Throttled like the platform console login (see {@link StoreLoginRateLimiter}): every attempt costs the
     * client IP a token; the per-account (tenant + email) budgets are charged before the password compare and refunded when
     * the password is right, so only failures count, and a browser holding this store's device cookie for the account
     * (bound to its current password hash) has budgets of its own that failures from other browsers never spend.
     *
     * <p>Exactly one BCrypt compare on every path that reaches it (the real hash, or a dummy one for an unknown email, an
     * account without a local password or a too-long password), and the same {@code 401 Bad credentials} for a wrong
     * password, an unknown email, another store's account and a deactivated account, so neither the answer nor the timing
     * tells whether the email exists in this store. Only the right password learns more (unverified e-mail).
     */
    @Override
    public LoginResponse login(LoginRequest request, HttpServletRequest httpRequest, HttpServletResponse response) {
        String ipKey = httpRequest == null ? "unknown" : ClientIps.rateLimitKey(httpRequest);
        loginRateLimiter.checkIp(ipKey);
        String email = request.email().strip().toLowerCase(Locale.ROOT);
        String password = PasswordPolicy.normalize(request.password());
        String slug = TenantContext.getSlug();

        Optional<User> found = userRepository.findByEmail(email);
        String stored = found.map(User::getPassword).filter(h -> !h.isBlank()).orElse(null);
        String hash = stored != null ? stored : dummyHash();
        String deviceCookie = StoreDeviceTokens.read(httpRequest, slug);
        Optional<String> deviceId = deviceTokens.verify(deviceCookie, slug, email, deviceTokens.credentialBinding(hash));
        StoreLoginRateLimiter.LoginAttempt attempt = loginRateLimiter.begin(slug, email, ipKey, deviceId.orElse(null));

        boolean tooLong = password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES;
        boolean passwordOk = passwordEncoder.matches(tooLong ? "" : password, hash) && stored != null && !tooLong;
        if (!passwordOk) {
            throw new BadCredentialsException(BAD_CREDENTIALS);
        }
        User user = found.get();
        if (!user.isEmailVerified()) {
            attempt.succeeded(); // the right password: not a guess, costs the account nothing
            throw new InactiveAccountException(UNVERIFIED);
        }
        if (!user.isActive()) {
            // a deactivated account answers like a wrong password and stays counted as a failure
            throw new BadCredentialsException(BAD_CREDENTIALS);
        }
        attempt.succeeded();

        if(featureFlagService.isEnabled(FeatureFlagKey.LOGIN_OTP, user.getRoles())){
            // the device cookie is issued once the e-mail code is verified, i.e. when the sign-in is complete
            String challengeToken = otpService.initiateLoginOtp(user.getEmail());
            return LoginResponse.builder()
                    .requiresOtp(true)
                    .challengeToken(challengeToken)
                    .email(user.getEmail())
                    .auth(null)
                    .build();
        }

        // Generate JWT tokens and set cookies
        authCookieUtil.setAuthCookies(null, response, user);
        deviceTokens.remember(response, slug, email, user.getPassword(), deviceCookie);
        return LoginResponse.builder()
                .requiresOtp(false)
                .challengeToken(null)
                .email(user.getEmail())
                .auth(buildAuthResponse(user))
                .build();
    }

    @Override
    public void register(RegistrationRequest request) {
        passwordsMatch(request.password(), request.confirmPassword());
        checkDuplicateRegistration(request.email().strip().toLowerCase());

        User newUser = UserMapper.toUser(request);
        newUser.setPassword(passwordEncoder.encode(PasswordPolicy.normalize(request.password())));

        User user = userRepository.save(newUser);
        otpService.sendRegistrationOtp(user.getEmail());
    }

    @Override
    public AuthResponse verifyRegistrationOtp(OtpVerificationRequest otpRequest, HttpServletResponse response, HttpServletRequest request){
        String normalizedEmail = otpRequest.email().strip().toLowerCase();
        boolean isValid = otpService.verifyRegistrationOtp(normalizedEmail, otpRequest.otp());

        if(!isValid){
            throw new BadRequestException("Invalid or expired OTP");
        }
        User user = userRepository.findByEmail(normalizedEmail)
                .orElseThrow(() -> new BadCredentialsException("User not found"));

        user.setEmailVerified(true);
        user.setActive(true);

        User savedUser = userRepository.save(user);
        log.info("User {} verified successfully", savedUser.getId());

        authCookieUtil.setAuthCookies(request,response, savedUser);
        return buildAuthResponse(savedUser);
    }

    @Override
    public AuthResponse verifyLoginOtp(LoginOtpVerificationRequest otpRequest, HttpServletRequest httpRequest,
                                       HttpServletResponse response) {
        String email = otpService.getEmailFromLoginChallenge(otpRequest.challengeToken());
        if(email == null){
            throw new BadRequestException("Invalid or expired login challenge");
        }

        boolean isValid = otpService.verifyLoginOtp(otpRequest.challengeToken(), otpRequest.otp());
        if(!isValid){
            throw new BadRequestException("Invalid or expired OTP");
        }

        String normalized = email.strip().toLowerCase(Locale.ROOT);
        User user = getActiveUserByEmail(normalized);
        authCookieUtil.setAuthCookies(null, response, user);
        String slug = TenantContext.getSlug();
        deviceTokens.remember(response, slug, normalized, user.getPassword(), StoreDeviceTokens.read(httpRequest, slug));
        return buildAuthResponse(user);
    }

    @Override
    public void resendRegistrationOtp(String email) {
        // Anti-enumeration: the same work and the same (success) outcome whether the address is unknown, already
        // verified or pending. Only a pending (unverified) account is actually emailed a code.
        String normalized = email.strip().toLowerCase();
        User user = userRepository.findByEmail(normalized).orElse(null);
        if (user != null && !user.isEmailVerified()) {
            otpService.sendRegistrationOtp(user.getEmail());
        } else {
            otpService.issueDecoyRegistrationOtp(normalized);
        }
    }

    @Override
    public void resendLoginOtp(LoginOtpResendRequest request) {
        otpService.resendLoginOtp(request.challengeToken());
    }

    @Override
    public AuthResponse loggedInUser() {
        User currentUser = authUserUtil.getCurrentUser();
        return buildAuthResponse(currentUser);
    }

    @Override
    public AuthResponse updateProfile(UpdateProfileRequest request) {
        User currentUser = requireCurrentUser();
        return buildAuthResponse(accountSelfService.updateFullName(currentUser.getId(), request.fullName()));
    }

    @Override
    public void changePassword(ChangePasswordRequest request, HttpServletResponse response) {
        User currentUser = requireCurrentUser();
        User saved = accountSelfService.changePassword(currentUser.getId(), request.currentPassword(),
                request.newPassword(), request.confirmPassword());
        // Every older token is now revoked (token version bumped); this session continues on fresh cookies.
        authCookieUtil.setAuthCookies(null, response, saved);
        // LOGIN-RL-01: every older device cookie is unbound by the new hash; this browser gets one bound to it.
        deviceTokens.remember(response, TenantContext.getSlug(), saved.getEmail().strip().toLowerCase(Locale.ROOT),
                saved.getPassword(), null);
    }

    private User requireCurrentUser() {
        User currentUser = authUserUtil.getCurrentUser();
        if (currentUser == null) {
            throw new BadCredentialsException("Not authenticated");
        }
        return currentUser;
    }

    @Override
    public void logout(HttpServletResponse response) {
        authCookieUtil.removeAuthCookies(response);
    }

    @Override
    public void forgotPassword(String email) {
        String normalizedEmail = email.strip().toLowerCase();
        userRepository.findByEmail(normalizedEmail)
                .ifPresent(user -> otpService.requestResetPasswordToken(normalizedEmail, user.getFullName()));
    }


    @Override
    public void resetPassword(ResetPasswordRequest resetPasswordRequest, String resetPasswordToken) {
        boolean isValid = otpService.verifyResetPasswordToken(resetPasswordToken);
        if(!isValid){
            throw new IllegalArgumentException("Invalid or expired token");
        }

        // Login strips before authenticating, so the stripped value is what must be compared, stored and checked.
        String newPassword = PasswordPolicy.normalize(resetPasswordRequest.password());
        if(!newPassword.equals(PasswordPolicy.normalize(resetPasswordRequest.confirmPassword()))){
            throw new BadRequestException("Passwords do not match");
        }

        String email = otpService.getEmailFromResetPasswordToken(resetPasswordToken);
        User user = getActiveUserByEmail(email.strip().toLowerCase());
        checkDuplicatePassword(user.getPassword(), newPassword);
        user.setPassword(passwordEncoder.encode(newPassword));
        // A reset is how an owner evicts a stolen session: every token minted before it stops working (same save as the hash).
        user.setTokenVersion(user.getTokenVersion() + 1);
        userRepository.save(user);

        log.info("Password reset successful for user {}", user.getId());
        otpService.invalidateResetPasswordToken(resetPasswordToken);
    }

    @Override
    public void refreshAccessToken(String refreshToken, HttpServletResponse response){
        authCookieUtil.refreshAccessToken(refreshToken, response);
    }

    private void checkDuplicatePassword(String encodedPassword, String password) {
        if(passwordEncoder.matches(password,encodedPassword)){
            throw new BadRequestException("New password cannot be same as current password");
        }
    }

    private void checkDuplicateRegistration(String email) {
        if(userRepository.existsByEmail(email)){
            throw new DuplicateResourceException("An account with this email already exists.");
        }
    }

    private void passwordsMatch(String password, String confirmPassword) {
        if(!PasswordPolicy.normalize(password).equals(PasswordPolicy.normalize(confirmPassword))){
            throw new BadRequestException("Passwords do not match.");
        }
    }

    private User getActiveUserByEmail(String email) {
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new BadCredentialsException("User not found"));
        if(!user.isActive()){
            throw new InactiveAccountException("User account is inactive");
        }
        return user;
    }

    private AuthResponse buildAuthResponse(User user){
        Set<com.app.enums.FrontDeskPermission> permissions =
                frontDeskAccessService.getEffectivePermissions(user);
        return AuthResponse.builder()
                .id(user.getId())
                .email(user.getEmail())
                .fullName(user.getFullName())
                .profilePicture(user.getImageUrl() != null ? user.getImageUrl() : "")
                .role(user.getRoles())
                .permissions(permissions)
                .shopName(com.app.tenancy.TenantContext.getDisplayName())
                .build();
    }
}
