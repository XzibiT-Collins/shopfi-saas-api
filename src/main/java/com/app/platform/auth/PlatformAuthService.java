package com.app.platform.auth;

import com.app.platform.enums.PlatformRole;
import com.app.platform.model.PlatformAdmin;
import com.app.platform.repository.PlatformAdminRepository;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/** Platform super-admin login / refresh / logout. Failure modes are deliberately indistinguishable. */
@Service
public class PlatformAuthService {

    static final String GENERIC_FAILURE = "Invalid email or password";
    static final String SESSION_FAILURE = "Invalid or expired session";

    private final PlatformAdminRepository admins;
    private final PasswordEncoder passwordEncoder;
    private final PlatformJwtService jwt;
    private final PlatformAuthCookies cookies;
    private final PlatformLoginRateLimiter limiter;
    /** Hash of a random value, same encoder/cost as real hashes: compared when no usable admin exists. */
    private final String dummyHash;
    private final TransactionTemplate tx;

    public PlatformAuthService(PlatformAdminRepository admins, PasswordEncoder passwordEncoder, PlatformJwtService jwt,
                               PlatformAuthCookies cookies, PlatformLoginRateLimiter limiter,
                               PlatformTransactionManager txManager) {
        this.tx = new TransactionTemplate(txManager);
        this.admins = admins;
        this.passwordEncoder = passwordEncoder;
        this.jwt = jwt;
        this.cookies = cookies;
        this.limiter = limiter;
        this.dummyHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    public PlatformAuthResponse login(PlatformLoginRequest request, String ipKey, HttpServletResponse response) {
        return login(request, ipKey, null, response);
    }

    /**
     * @param deviceToken the {@code platformDevice} cookie, or null. LAUNCH-01 (PLAT-03 AC2): only FAILED attempts count
     *                    against an account; a browser that signed in to this email before is counted on its own, so failures
     *                    from other addresses never lock the real admin out of it (see {@link PlatformLoginRateLimiter}).
     */
    public PlatformAuthResponse login(PlatformLoginRequest request, String ipKey, String deviceToken,
                                      HttpServletResponse response) {
        // Defense in depth behind bean validation: never feed BCrypt more than 72 bytes (silent truncation).
        if (request.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PlatformLoginRequest.MAX_PASSWORD_BYTES) {
            throw new com.app.exception.BadRequestException("Invalid request");
        }
        limiter.checkLoginIp(ipKey);
        String email = request.email().strip().toLowerCase(Locale.ROOT);

        Optional<PlatformAdmin> found = admins.findByEmailIgnoreCase(email);
        // Always exactly one BCrypt compare: against the real hash when the admin exists (even if inactive, so an
        // inactive account costs the same and never answers differently), otherwise against the dummy hash.
        String hash = found.map(PlatformAdmin::getPassword).orElse(dummyHash);
        // A device cookie counts only while it is bound to the CURRENT password hash: a password change makes every
        // cookie collected before it worthless (review B1). Unknown emails compare with the dummy hash: never a match.
        Optional<String> deviceId = jwt.verifyDevice(deviceToken, email, jwt.credentialBinding(hash));
        PlatformLoginRateLimiter.LoginAttempt attempt = limiter.beginLogin(email, ipKey, deviceId.orElse(null));
        boolean passwordOk = passwordEncoder.matches(request.password(), hash);

        if (found.isEmpty() || !passwordOk || !found.get().isActive()) {
            throw new BadCredentialsException(GENERIC_FAILURE);
        }
        PlatformAdmin admin = found.get();
        attempt.succeeded();
        issueSession(admin, response, true);
        // the same id again when this browser was already known (renewed lifetime), a new one otherwise
        cookies.setDevice(response, jwt.issueDevice(email, deviceId.orElseGet(() -> UUID.randomUUID().toString()),
                jwt.credentialBinding(admin.getPassword())));
        return toResponse(admin);
    }

    public PlatformAuthResponse refresh(HttpServletRequest request, String ipKey, HttpServletResponse response) {
        limiter.checkRefreshIp(ipKey);
        String token = PlatformAuthCookies.read(request, PlatformAuthCookies.REFRESH_COOKIE);
        // API-RD-07: a refresh token minted before the admin's last password change (tv claim) is dead.
        Optional<PlatformAdmin> admin = jwt.verify(token, PlatformJwtService.TYPE_REFRESH)
                .flatMap(c -> admins.findByEmailIgnoreCase(c.getSubject())
                        .filter(a -> PlatformJwtService.tokenVersion(c) == a.getTokenVersion()))
                .filter(PlatformAdmin::isActive);
        if (admin.isEmpty()) {
            cookies.clear(response);
            throw new BadCredentialsException(SESSION_FAILURE);
        }
        issueSession(admin.get(), response, false);
        return toResponse(admin.get());
    }

    static final String WRONG_CURRENT = "Current password is incorrect";

    /**
     * API-RD-07 AC1. Requires the CURRENT password (a stolen access cookie alone cannot take the account over),
     * applies the signup/reset password policy, refuses reuse of the current password, then bumps the admin's
     * {@code token_version} in the same transaction as the new hash: every access and refresh token minted before
     * (any browser) stops working. The session that made the change is re-issued at the new version AFTER the commit.
     * The admin row is locked, so two concurrent changes serialise and the second one sees the new hash.
     */
    public PlatformAuthResponse changePassword(PlatformPrincipal actor, PlatformChangePasswordRequest request,
                                               String ipKey, HttpServletResponse response) {
        limiter.checkChangePassword(ipKey, actor.id());
        PlatformAdmin admin = tx.execute(status -> {
            PlatformAdmin locked = admins.lockById(actor.id())
                    .filter(PlatformAdmin::isActive)
                    .orElseThrow(() -> new BadCredentialsException(SESSION_FAILURE));
            // Exactly one BCrypt compare, then the policy: a wrong current password never reveals policy details.
            if (!passwordEncoder.matches(request.currentPassword(), locked.getPassword())) {
                limiter.recordChangePasswordFailure(ipKey, actor.id());
                throw new com.app.exception.ApiCodeException(
                        org.springframework.http.HttpStatus.BAD_REQUEST, "CURRENT_PASSWORD_INCORRECT", WRONG_CURRENT);
            }
            String violation = com.app.validation.PasswordPolicy.violation(request.newPassword());
            if (violation != null) {
                throw new com.app.exception.BadRequestException(violation);
            }
            if (passwordEncoder.matches(request.newPassword(), locked.getPassword())) {
                throw new com.app.exception.BadRequestException(
                        "New password cannot be same as current password");
            }
            // Platform login does not strip, so the password is stored exactly as typed (no normalisation either way).
            locked.setPassword(passwordEncoder.encode(request.newPassword()));
            locked.setTokenVersion(locked.getTokenVersion() + 1);
            return admins.saveAndFlush(locked);
        });
        issueSession(admin, response, true);
        // the old device cookies are now unbound (new hash): this browser gets one bound to the new password
        cookies.setDevice(response, jwt.issueDevice(admin.getEmail().toLowerCase(Locale.ROOT), UUID.randomUUID().toString(),
                jwt.credentialBinding(admin.getPassword())));
        return toResponse(admin);
    }

    /**
     * LAUNCH-01 (PLAT-03 AC1): server-side sign-out. When the request carries a current platform refresh token (or, failing
     * that, a current access token), the admin's {@code token_version} is bumped, so that refresh token can no longer mint
     * access tokens and every access token stops working at once (both are checked against the version on every use). This
     * signs the admin out on every browser ("sign out everywhere"; the token model has no per-session id). A request
     * without a valid, current token only clears the cookies. Always answers the same.
     */
    public void logout(HttpServletRequest request, HttpServletResponse response) {
        Optional<Claims> claims = jwt.verify(PlatformAuthCookies.read(request, PlatformAuthCookies.REFRESH_COOKIE),
                        PlatformJwtService.TYPE_REFRESH)
                .or(() -> jwt.verify(PlatformAuthCookies.read(request, PlatformAuthCookies.ACCESS_COOKIE),
                        PlatformJwtService.TYPE_ACCESS));
        claims.ifPresent(c -> tx.executeWithoutResult(s -> admins.findByEmailIgnoreCase(c.getSubject())
                .ifPresent(a -> admins.revokeTokens(a.getId(), PlatformJwtService.tokenVersion(c)))));
        cookies.clear(response);
    }

    private void issueSession(PlatformAdmin admin, HttpServletResponse response, boolean withRefresh) {
        cookies.setAccess(response, jwt.issueAccess(admin.getId(), admin.getEmail(), admin.getFullName(),
                admin.getTokenVersion()));
        if (withRefresh) {
            cookies.setRefresh(response, jwt.issueRefresh(admin.getId(), admin.getEmail(), admin.getFullName(),
                    admin.getTokenVersion()));
        }
    }

    private static PlatformAuthResponse toResponse(PlatformAdmin admin) {
        return new PlatformAuthResponse(admin.getEmail(), admin.getFullName(), PlatformRole.SUPER_ADMIN.name());
    }
}
