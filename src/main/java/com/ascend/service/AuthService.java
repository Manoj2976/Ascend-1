package com.ascend.service;

import com.ascend.config.AscendProperties;
import com.ascend.domain.User;
import com.ascend.domain.UserSettings;
import com.ascend.dto.AuthDtos.AuthResponse;
import com.ascend.dto.AuthDtos.LoginRequest;
import com.ascend.dto.AuthDtos.LoginResponse;
import com.ascend.dto.AuthDtos.MessageResponse;
import com.ascend.dto.AuthDtos.RegisterRequest;
import com.ascend.dto.AuthDtos.RegisterResponse;
import com.ascend.repo.UserRepository;
import com.ascend.repo.UserSettingsRepository;
import com.ascend.security.JwtService;
import com.ascend.web.ApiException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Service
@RequiredArgsConstructor
public class AuthService {
    private final UserRepository users;
    private final UserSettingsRepository settingsRepo;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final AscendProperties props;
    private final EmailVerificationService verification;

    @Transactional
    public RegisterResponse register(RegisterRequest r) {
        if (!props.allowRegistration()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Registration is closed");
        }
        String email = normalize(r.email());
        if (users.existsByEmail(email)) throw new ApiException(HttpStatus.CONFLICT, "That email is already registered");

        User u = new User();
        u.setEmail(email);
        u.setPasswordHash(encoder.encode(r.password()));
        u.setEmailVerified(Boolean.FALSE);
        users.save(u);

        UserSettings s = new UserSettings(u.getId());
        s.setName(r.name() == null ? "" : r.name().trim());
        settingsRepo.save(s);

        verification.issueAndSend(u);
        return new RegisterResponse(true, u.getEmail(),
                "Please check your email for a verification code to verify your account before signing in.");
    }

    /**
     * Sign-in step 1: email + password. The password is checked first, so a
     * wrong password gets the same generic 401 whether or not the account
     * exists or is verified. Unverified accounts are sent to signup
     * verification. Verified accounts either get a JWT directly (login OTP
     * disabled, the safe-rollout default) or, when LOGIN_OTP_ENABLED is on,
     * an emailed sign-in code and NO token until step 2 succeeds.
     */
    @Transactional
    public LoginResponse login(LoginRequest r) {
        User u = authenticate(r.email(), r.password());
        requireVerified(u);
        if (!verification.loginOtpEnabled()) {
            AuthResponse auth = issueToken(u);
            return new LoginResponse(auth.token(), auth.email(), auth.name(), false, null);
        }
        if (!verification.loginOtpReady()) {
            // Enabled but SMTP is not fully configured: fail closed rather
            // than silently dropping the second factor. Fix the SMTP env
            // vars, or set LOGIN_OTP_ENABLED=false and redeploy.
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Email sign-in codes are temporarily unavailable. Please try again later.",
                    "LOGIN_OTP_UNAVAILABLE", u.getEmail());
        }
        verification.issueLoginCode(u);
        return new LoginResponse(null, u.getEmail(), null, true,
                EmailVerificationService.LOGIN_OTP_MESSAGE);
    }

    /** Sign-in step 2: redeem the emailed code; only now is a JWT issued. */
    public AuthResponse verifyLoginOtp(String email, String code) {
        User u = verification.verifyLoginCode(email, code);
        return issueToken(u);
    }

    /**
     * Resend the sign-in code. The password is re-checked (generic 401 on
     * failure) so nobody can spam codes to, or invalidate the challenge of,
     * an account whose password they do not know.
     */
    @Transactional
    public MessageResponse resendLoginOtp(String email, String password) {
        User u = authenticate(email, password);
        requireVerified(u);
        if (verification.loginOtpReady()) {
            verification.resendLoginCode(u);
        }
        return new MessageResponse(EmailVerificationService.LOGIN_RESEND_MESSAGE);
    }

    private User authenticate(String email, String password) {
        if (email == null || email.isBlank() || password == null || password.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Wrong email or password");
        }
        return users.findByEmail(normalize(email))
                .filter(x -> encoder.matches(password, x.getPasswordHash()))
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "Wrong email or password"));
    }

    private static void requireVerified(User u) {
        // Null = account from before email verification existed; treated as verified.
        if (Boolean.FALSE.equals(u.getEmailVerified())) {
            throw new ApiException(HttpStatus.FORBIDDEN,
                    "Please verify your email before signing in. Check your inbox for the verification code.",
                    "EMAIL_NOT_VERIFIED", u.getEmail());
        }
    }

    private AuthResponse issueToken(User u) {
        String name = settingsRepo.findById(u.getId()).map(UserSettings::getName).orElse("");
        return new AuthResponse(jwt.issue(u.getId(), u.getTokenVersion()), u.getEmail(), name);
    }

    /** OTP code ({email, code}) is primary; the emailed link ({token}) also works. */
    public MessageResponse verifyEmail(String email, String code, String token) {
        if (code != null && !code.isBlank()) {
            verification.verifyCode(email, code);
        } else {
            verification.verifyToken(token);
        }
        return new MessageResponse("Your email has been verified. You can now sign in.");
    }

    public MessageResponse resendVerification(String email) {
        verification.resend(email);
        return new MessageResponse(EmailVerificationService.RESEND_MESSAGE);
    }

    /**
     * Forgot password: always the same generic answer, whether or not the
     * account exists, so this cannot be used to probe registered emails.
     */
    public MessageResponse forgotPassword(String email) {
        verification.requestPasswordReset(email);
        return new MessageResponse(EmailVerificationService.RESET_REQUEST_MESSAGE);
    }

    /**
     * Redeem a reset code/link and set the new password (BCrypt, same
     * 8-100 validation as registration, enforced by the DTO before this
     * runs so a weak password never burns the code). Bumping tokenVersion
     * invalidates every existing session; all outstanding OTP/reset
     * challenges are killed. No JWT is issued here — the user signs in
     * with the new password (+ login OTP when enabled) as usual.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public MessageResponse resetPassword(String email, String code, String token, String newPassword) {
        User u = (code != null && !code.isBlank())
                ? verification.redeemPasswordResetCode(email, code)
                : verification.redeemPasswordResetToken(token);
        u.setPasswordHash(encoder.encode(newPassword));
        u.setTokenVersion(u.getTokenVersion() + 1);
        users.save(u);
        verification.invalidateAllChallenges(u);
        return new MessageResponse(
                "Your password has been reset. Sign in with your new password.");
    }

    private static String normalize(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
